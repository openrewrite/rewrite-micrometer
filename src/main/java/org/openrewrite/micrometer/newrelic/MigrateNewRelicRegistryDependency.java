/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.micrometer.newrelic;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.gradle.IsBuildGradle;
import org.openrewrite.gradle.RemoveDependency;
import org.openrewrite.gradle.RemoveRedundantDependencyVersions;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.trait.GradleMultiDependency;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.maven.*;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.properties.PropertiesParser;
import org.openrewrite.properties.tree.Properties;
import org.openrewrite.xml.RemoveContentVisitor;
import org.openrewrite.xml.tree.Content;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.openrewrite.micrometer.newrelic.NewRelicRepository.*;
import static org.openrewrite.micrometer.newrelic.NewRelicTypes.ARTIFACT_ID;
import static org.openrewrite.micrometer.newrelic.NewRelicTypes.GROUP_ID;

/**
 * Replaces {@code com.newrelic.telemetry:micrometer-registry-new-relic} with {@code io.micrometer:micrometer-registry-otlp}
 * in the version of Micrometer the project already resolves, raising Micrometer to 1.12 where it is older than 1.11.
 */
@Value
@EqualsAndHashCode(callSuper = false)
public class MigrateNewRelicRegistryDependency extends ScanningRecipe<MigrateNewRelicRegistryDependency.Accumulator> {

    @Getter
    String displayName = "Replace the New Relic Micrometer registry dependency with the OTLP registry";

    @Getter
    String description = "Replaces `com.newrelic.telemetry:micrometer-registry-new-relic` with `io.micrometer:micrometer-registry-otlp` " +
                         "in the version of Micrometer the project resolves, leaving the version off where Spring Boot or a BOM manages it. " +
                         "A project on Micrometer older than 1.11, whose `OtlpConfig` can't send New Relic's `api-key` header, " +
                         "gets Micrometer " + MICROMETER_VERSION + " through the `micrometer.version` property Spring Boot's dependency management reads, " +
                         "set where the project's modules share it, or through its own `micrometer-core` declaration. " +
                         "A repository whose code doesn't use the registry has the dependency removed, since nothing reports through it, " +
                         "and keeps a managed version, which a parent or BOM may publish for other repositories. " +
                         "A repository with a use `MigrateNewRelicRegistryCode` can't migrate is left as it is, and so is one whose builds " +
                         "get the registry from somewhere this recipe can't change, such as a version catalog or a parent outside the repository.";

    @Override
    public Set<String> getTags() {
        return Collections.singleton("micrometer");
    }

    public static class Accumulator {
        final NewRelicRepository repository = new NewRelicRepository();

        /**
         * How often each Maven property is referenced in the repository's poms, and how often as the version of a
         * New Relic registry dependency or managed dependency. A property referenced only by the ones the migration
         * changes or removes is unused once it is done.
         */
        final Map<String, Integer> propertyReferences = new HashMap<>();
        final Map<String, Integer> newRelicVersionReferences = new HashMap<>();
        final Map<String, Integer> newRelicManagedVersionReferences = new HashMap<>();

        boolean isUnusedAfterMigration(String property) {
            int references = newRelicVersionReferences.getOrDefault(property, 0);
            if (repository.usesNewRelic) {
                references += newRelicManagedVersionReferences.getOrDefault(property, 0);
            }
            return references > 0 && references == propertyReferences.getOrDefault(property, 0);
        }
    }

    @Override
    public Accumulator getInitialValue(ExecutionContext ctx) {
        return new Accumulator();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Accumulator acc) {
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof SourceFile) {
                    acc.repository.scan((SourceFile) tree, ctx);
                    if (tree instanceof Xml.Document && ((SourceFile) tree).getMarkers().findFirst(MavenResolutionResult.class).isPresent()) {
                        countPropertyReferences((Xml.Document) tree, acc);
                    }
                }
                return tree;
            }
        };
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator acc) {
        NewRelicRepository repository = acc.repository;
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (!(tree instanceof SourceFile) || repository.usesNewRelic && !repository.migrates()) {
                    return tree;
                }
                SourceFile sourceFile = (SourceFile) tree;
                Path path = sourceFile.getSourcePath();
                if (sourceFile instanceof Xml.Document && repository.mavenModules.containsKey(path)) {
                    return visitPom((Xml.Document) sourceFile, repository.mavenModules.get(path), ctx);
                }
                if (sourceFile instanceof JavaSourceFile && repository.gradleBuilds.containsKey(path)) {
                    return visitGradleBuild((JavaSourceFile) sourceFile, repository.gradleBuilds.get(path), ctx);
                }
                if (repository.usesNewRelic && sourceFile instanceof Properties.File &&
                    "gradle.properties".equals(path.getFileName().toString()) &&
                    repository.plan().gradlePropertiesDirectories.contains(parent(path))) {
                    return org.openrewrite.properties.AddProperty.builder()
                            .property(MICROMETER_VERSION_PROPERTY).value(MICROMETER_VERSION).build()
                            .getVisitor().visitNonNull(sourceFile, ctx);
                }
                return tree;
            }

            private Tree visitPom(Xml.Document pom, MavenModule module, ExecutionContext ctx) {
                Tree t = pom;
                if (!repository.usesNewRelic) {
                    if (!module.requestsNewRelic) {
                        return pom;
                    }
                    // A managed version stays, since a parent or BOM manages it for other repositories too
                    t = new RemoveNewRelicDependency().visitNonNull(t, ctx);
                } else {
                    NewRelicRepository.Plan plan = repository.plan();
                    if (plan.micrometerVersionProperties.contains(module.path)) {
                        t = new AddProperty(MICROMETER_VERSION_PROPERTY, MICROMETER_VERSION, false, false)
                                .getVisitor().visitNonNull(t, ctx);
                    }
                    Change change = plan.changes.get(module.path);
                    if (change == null) {
                        return t;
                    }
                    if (change.raiseMicrometerCore) {
                        t = new ChangeDependencyGroupIdAndArtifactId(MICROMETER_GROUP_ID, MICROMETER_CORE,
                                null, null, MICROMETER_VERSION, null)
                                .getVisitor().visitNonNull(t, ctx);
                    }
                    // The versions are set here rather than by ChangeDependencyGroupIdAndArtifactId, which decides
                    // whether the OTLP registry is managed from a model that a failed re-resolution leaves stale,
                    // and which writes the new version into a property named for the New Relic registry
                    t = new NewRelicVersion(change.otlpVersion).visitNonNull(t, ctx);
                    t = new ChangeDependencyGroupIdAndArtifactId(GROUP_ID, ARTIFACT_ID,
                            MICROMETER_GROUP_ID, OTLP_ARTIFACT_ID, null, null, false, false)
                            .getVisitor().visitNonNull(t, ctx);
                    if (module.managesNewRelic) {
                        t = change.otlpVersion == null ?
                                new RemoveManagedDependency(GROUP_ID, ARTIFACT_ID, null).getVisitor().visitNonNull(t, ctx) :
                                new ChangeManagedDependencyGroupIdAndArtifactId(GROUP_ID, ARTIFACT_ID, MICROMETER_GROUP_ID, OTLP_ARTIFACT_ID, null)
                                        .getVisitor().visitNonNull(t, ctx);
                    }
                }
                Set<String> properties = new HashSet<>(acc.newRelicVersionReferences.keySet());
                properties.addAll(acc.newRelicManagedVersionReferences.keySet());
                for (String property : properties) {
                    if (acc.isUnusedAfterMigration(property)) {
                        t = new RemoveProperty(property).getVisitor().visitNonNull(t, ctx);
                    }
                }
                return t;
            }

            private Tree visitGradleBuild(JavaSourceFile build, GradleBuild gradleBuild, ExecutionContext ctx) {
                if (gradleBuild.newRelicDeclarations == 0) {
                    return build;
                }
                if (!repository.usesNewRelic) {
                    return new RemoveDependency(GROUP_ID, ARTIFACT_ID, null).getVisitor().visitNonNull(build, ctx);
                }
                Change change = repository.plan().changes.get(gradleBuild.path);
                if (change == null || change.otlpVersion == null) {
                    return build;
                }
                Tree t = build;
                if (change.raiseMicrometerCore) {
                    t = new GradleDeclarations(MICROMETER_GROUP_ID, MICROMETER_CORE, null, null, MICROMETER_VERSION)
                            .visitNonNull(t, ctx);
                }
                t = new GradleDeclarations(GROUP_ID, ARTIFACT_ID, MICROMETER_GROUP_ID, OTLP_ARTIFACT_ID, change.otlpVersion)
                        .visitNonNull(t, ctx);
                // Leave the version to Spring's dependency management or a platform where it manages the same one
                return new RemoveRedundantDependencyVersions(MICROMETER_GROUP_ID, OTLP_ARTIFACT_ID, null)
                        .getVisitor().visitNonNull(t, ctx);
            }
        };
    }

    @Override
    public Collection<? extends SourceFile> generate(Accumulator acc, ExecutionContext ctx) {
        if (!acc.repository.migrates()) {
            return emptyList();
        }
        List<SourceFile> generated = new ArrayList<>();
        for (Path directory : acc.repository.plan().gradlePropertiesDirectories) {
            Path properties = directory.resolve("gradle.properties");
            if (!acc.repository.gradlePropertiesFiles.contains(properties)) {
                PropertiesParser.builder().build()
                        .parseInputs(singletonList(Parser.Input.fromString(properties,
                                MICROMETER_VERSION_PROPERTY + "=" + MICROMETER_VERSION + "\n")), null, ctx)
                        .forEach(generated::add);
                acc.repository.gradlePropertiesFiles.add(properties);
            }
        }
        return generated;
    }

    private static final Pattern PROPERTY_REFERENCE = Pattern.compile("\\$\\{([^}]+)}");

    private static void countPropertyReferences(Xml.Document pom, Accumulator acc) {
        Matcher matcher = PROPERTY_REFERENCE.matcher(pom.printAll());
        while (matcher.find()) {
            acc.propertyReferences.merge(matcher.group(1), 1, Integer::sum);
        }
        new MavenIsoVisitor<Accumulator>() {
            @Override
            public Xml.Tag visitTag(Xml.Tag tag, Accumulator a) {
                boolean dependency = isDependencyTag(GROUP_ID, ARTIFACT_ID);
                if (dependency || isManagedDependencyTag(GROUP_ID, ARTIFACT_ID)) {
                    Map<String, Integer> references = dependency ? a.newRelicVersionReferences : a.newRelicManagedVersionReferences;
                    tag.getChildValue("version")
                            .map(String::trim)
                            .filter(version -> version.startsWith("${") && version.endsWith("}"))
                            .ifPresent(version -> references.merge(version.substring(2, version.length() - 1), 1, Integer::sum));
                    return tag;
                }
                return super.visitTag(tag, a);
            }
        }.visit(pom, acc);
    }

    /**
     * Removes the New Relic registry dependency. Unlike {@code RemoveDependency}, it keeps the comment before the
     * dependency unless that comment is about New Relic, since it is as often something commented out above it.
     */
    private static class RemoveNewRelicDependency extends MavenIsoVisitor<ExecutionContext> {
        @Override
        public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
            if (isDependencyTag(GROUP_ID, ARTIFACT_ID)) {
                Xml.Comment comment = newRelicCommentBefore(tag);
                if (comment != null) {
                    doAfterVisit(new RemoveContentVisitor<>(comment, false, false));
                }
                doAfterVisit(new RemoveContentVisitor<>(tag, true, false));
                maybeUpdateModel();
                return tag;
            }
            return super.visitTag(tag, ctx);
        }

        private Xml.@Nullable Comment newRelicCommentBefore(Xml.Tag tag) {
            Object parent = getCursor().getParentOrThrow().getValue();
            if (parent instanceof Xml.Tag) {
                List<? extends Content> content = ((Xml.Tag) parent).getContent();
                int index = content == null ? -1 : content.indexOf(tag);
                if (index > 0 && content.get(index - 1) instanceof Xml.Comment) {
                    Xml.Comment comment = (Xml.Comment) content.get(index - 1);
                    if (comment.getText().toLowerCase(Locale.ROOT).contains("relic")) {
                        return comment;
                    }
                }
            }
            return null;
        }
    }

    /**
     * Gives each New Relic registry dependency the OTLP registry's version, or takes the version off where a BOM
     * manages the OTLP registry.
     */
    private static class NewRelicVersion extends MavenIsoVisitor<ExecutionContext> {
        private final @Nullable String version;

        NewRelicVersion(@Nullable String version) {
            this.version = version;
        }

        @Override
        public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
            if (!isDependencyTag(GROUP_ID, ARTIFACT_ID) && !isManagedDependencyTag(GROUP_ID, ARTIFACT_ID)) {
                return super.visitTag(tag, ctx);
            }
            Optional<Xml.Tag> versionTag = tag.getChild("version");
            if (!versionTag.isPresent()) {
                return tag;
            }
            if (version == null) {
                return (Xml.Tag) new RemoveContentVisitor<ExecutionContext>(versionTag.get(), false, true)
                        .visitNonNull(tag, ctx, getCursor().getParentOrThrow());
            }
            return tag.withChildValue("version", version);
        }
    }

    /**
     * Changes each Gradle declaration of a dependency, in whatever notation, including several dependencies in one
     * call. A version in a variable becomes a literal, since the variable may be read elsewhere too.
     */
    private static class GradleDeclarations extends JavaIsoVisitor<ExecutionContext> {
        private final String groupId;
        private final String artifactId;
        private final @Nullable String newGroupId;
        private final @Nullable String newArtifactId;
        private final String version;

        GradleDeclarations(String groupId, String artifactId, @Nullable String newGroupId, @Nullable String newArtifactId,
                           String version) {
            this.groupId = groupId;
            this.artifactId = artifactId;
            this.newGroupId = newGroupId;
            this.newArtifactId = newArtifactId;
            this.version = version;
        }

        @Override
        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
            return GradleMultiDependency.matcher().groupId(groupId).artifactId(artifactId).get(getCursor())
                    .map(multi -> multi.map(dependency -> {
                        if (newGroupId == null && dependency.getDeclaredVersion() == null) {
                            // A version-less declaration of a dependency that only gets a new version is managed
                            return dependency.getTree();
                        }
                        if (newGroupId != null) {
                            dependency = dependency.withDeclaredGroupId(newGroupId);
                        }
                        if (newArtifactId != null) {
                            dependency = dependency.withDeclaredArtifactId(newArtifactId);
                        }
                        return dependency.withDeclaredVersion(version).getTree();
                    }))
                    .orElse(m);
        }
    }
}
