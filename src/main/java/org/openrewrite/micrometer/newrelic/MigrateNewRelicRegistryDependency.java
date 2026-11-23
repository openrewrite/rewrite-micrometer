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
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradlePluginDescriptor;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.maven.tree.*;
import org.openrewrite.properties.PropertiesParser;
import org.openrewrite.properties.tree.Properties;
import org.openrewrite.semver.LatestRelease;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;
import java.util.*;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.openrewrite.micrometer.newrelic.NewRelicTypes.ARTIFACT_ID;
import static org.openrewrite.micrometer.newrelic.NewRelicTypes.GROUP_ID;

/**
 * Replaces {@code com.newrelic.telemetry:micrometer-registry-new-relic} with {@code io.micrometer:micrometer-registry-otlp}
 * in the version of Micrometer the project already resolves, raising Micrometer to 1.12 where it is older than 1.11.
 */
@Value
@EqualsAndHashCode(callSuper = false)
public class MigrateNewRelicRegistryDependency extends ScanningRecipe<MigrateNewRelicRegistryDependency.Accumulator> {

    /**
     * The newest Micrometer 1.12. {@code OtlpConfig} has {@code headers()} and {@code aggregationTemporality()} since
     * 1.11, and 1.12 is the last line whose Prometheus registry keeps the {@code io.micrometer.prometheus} package
     * that Spring Boot 2 and 3.0 to 3.2 configure.
     */
    static final String MICROMETER_VERSION = "1.12.13";

    private static final String MICROMETER_GROUP_ID = "io.micrometer";
    private static final String OTLP_ARTIFACT_ID = "micrometer-registry-otlp";
    private static final String MICROMETER_VERSION_PROPERTY = "micrometer.version";
    private static final String SPRING_DEPENDENCY_MANAGEMENT = "io.spring.dependency-management";

    @Getter
    String displayName = "Replace the New Relic Micrometer registry dependency with the OTLP registry";

    @Getter
    String description = "Replaces `com.newrelic.telemetry:micrometer-registry-new-relic` with `io.micrometer:micrometer-registry-otlp` " +
                         "in the version of Micrometer the project resolves, leaving the version off where Spring Boot or a BOM manages it. " +
                         "A project on Micrometer older than 1.11, whose `OtlpConfig` can't send New Relic's `api-key` header, " +
                         "gets Micrometer " + MICROMETER_VERSION + " through the `micrometer.version` property Spring Boot's dependency management reads, " +
                         "or through its own `micrometer-core` declaration. " +
                         "A repository whose code doesn't use the registry has the dependency removed, since nothing reports through it. " +
                         "A repository with a use `MigrateNewRelicRegistryCode` can't migrate is left as it is.";

    @Override
    public Set<String> getTags() {
        return Collections.singleton("micrometer");
    }

    public static class Accumulator {
        boolean usesNewRelic;
        boolean unsupported;
        final Set<Path> gradlePropertiesFiles = new HashSet<>();
        final Set<Path> settingsDirectories = new HashSet<>();
        final Set<Path> gradleBuildsToRaise = new LinkedHashSet<>();

        /**
         * The directories of the Gradle builds whose {@code gradle.properties} gets the newer Micrometer version.
         */
        Set<Path> gradlePropertiesDirectoriesToRaise() {
            Set<Path> directories = new LinkedHashSet<>();
            for (Path build : gradleBuildsToRaise) {
                Path directory = parent(build);
                Path root = directory;
                for (Path d = directory; d != null; d = d.getParent()) {
                    if (settingsDirectories.contains(d)) {
                        root = d;
                        break;
                    }
                }
                directories.add(root);
            }
            return directories;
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
                if (!(tree instanceof SourceFile)) {
                    return tree;
                }
                SourceFile sourceFile = (SourceFile) tree;
                Path path = sourceFile.getSourcePath();
                if (tree instanceof JavaSourceFile && UnsupportedNewRelicUsage.usesNewRelic((JavaSourceFile) tree)) {
                    acc.usesNewRelic = true;
                    if (!acc.unsupported) {
                        UnsupportedNewRelicUsage unsupported = new UnsupportedNewRelicUsage();
                        unsupported.visit(tree, ctx);
                        acc.unsupported = unsupported.found;
                    }
                }
                Optional<GradleProject> gradle = sourceFile.getMarkers().findFirst(GradleProject.class);
                if (gradle.isPresent() && tree instanceof JavaSourceFile && IsBuildGradle.matches(path) && declaresNewRelic(gradle.get()) &&
                    needsNewerMicrometer(micrometerVersion(gradle.get())) && !declaresMicrometerCore(gradle.get()) &&
                    appliesSpringDependencyManagement(gradle.get())) {
                    acc.gradleBuildsToRaise.add(path);
                }
                String fileName = path.getFileName().toString();
                if ("gradle.properties".equals(fileName)) {
                    acc.gradlePropertiesFiles.add(path);
                } else if (fileName.startsWith("settings.gradle")) {
                    acc.settingsDirectories.add(parent(path));
                }
                return tree;
            }
        };
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator acc) {
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (acc.unsupported || !(tree instanceof SourceFile)) {
                    return tree;
                }
                SourceFile sourceFile = (SourceFile) tree;
                Optional<MavenResolutionResult> maven = sourceFile.getMarkers().findFirst(MavenResolutionResult.class);
                if (maven.isPresent() && sourceFile instanceof Xml.Document) {
                    return visitPom((Xml.Document) sourceFile, maven.get(), ctx);
                }
                Optional<GradleProject> gradle = sourceFile.getMarkers().findFirst(GradleProject.class);
                if (gradle.isPresent() && sourceFile instanceof JavaSourceFile && IsBuildGradle.matches(sourceFile.getSourcePath())) {
                    return visitGradleBuild(sourceFile, gradle.get(), ctx);
                }
                if (sourceFile instanceof Properties.File &&
                    acc.gradlePropertiesDirectoriesToRaise().contains(parent(sourceFile.getSourcePath()))) {
                    return org.openrewrite.properties.AddProperty.builder()
                            .property(MICROMETER_VERSION_PROPERTY).value(MICROMETER_VERSION).build()
                            .getVisitor().visitNonNull(sourceFile, ctx);
                }
                return tree;
            }

            private Tree visitPom(Xml.Document pom, MavenResolutionResult result, ExecutionContext ctx) {
                boolean declares = declaresNewRelic(result.getPom().getRequested());
                boolean manages = managesNewRelic(result.getPom().getRequested());
                if (!declares && !manages) {
                    return pom;
                }
                if (!acc.usesNewRelic) {
                    Tree t = new org.openrewrite.maven.RemoveDependency(GROUP_ID, ARTIFACT_ID, null).getVisitor().visitNonNull(pom, ctx);
                    if (manages) {
                        t = new org.openrewrite.maven.ChangeManagedDependencyGroupIdAndArtifactId(GROUP_ID, ARTIFACT_ID,
                                MICROMETER_GROUP_ID, OTLP_ARTIFACT_ID, otlpVersion(micrometerVersion(result)))
                                .getVisitor().visitNonNull(t, ctx);
                    }
                    return t;
                }

                String micrometer = micrometerVersion(result);
                Tree t = pom;
                if (needsNewerMicrometer(micrometer)) {
                    if (result.getPom().getProperties().containsKey(MICROMETER_VERSION_PROPERTY)) {
                        t = new org.openrewrite.maven.AddProperty(MICROMETER_VERSION_PROPERTY, MICROMETER_VERSION, false, false)
                                .getVisitor().visitNonNull(t, ctx);
                    } else if (declaresMicrometerCore(result.getPom().getRequested())) {
                        t = new org.openrewrite.maven.ChangeDependencyGroupIdAndArtifactId(MICROMETER_GROUP_ID, "micrometer-core",
                                null, null, MICROMETER_VERSION, null)
                                .getVisitor().visitNonNull(t, ctx);
                    }
                }
                return new org.openrewrite.maven.ChangeDependencyGroupIdAndArtifactId(GROUP_ID, ARTIFACT_ID,
                        MICROMETER_GROUP_ID, OTLP_ARTIFACT_ID, otlpVersion(micrometer), null, false, true)
                        .getVisitor().visitNonNull(t, ctx);
            }

            private Tree visitGradleBuild(SourceFile build, GradleProject project, ExecutionContext ctx) {
                if (!declaresNewRelic(project)) {
                    return build;
                }
                if (!acc.usesNewRelic) {
                    return new org.openrewrite.gradle.RemoveDependency(GROUP_ID, ARTIFACT_ID, null)
                            .getVisitor().visitNonNull(build, ctx);
                }
                String micrometer = micrometerVersion(project);
                Tree t = build;
                if (needsNewerMicrometer(micrometer)) {
                    if (declaresMicrometerCore(project)) {
                        org.openrewrite.gradle.ChangeDependency upgrade = new org.openrewrite.gradle.ChangeDependency(
                                MICROMETER_GROUP_ID, "micrometer-core", null, null, MICROMETER_VERSION, null, false, true);
                        t = upgrade.getVisitor(upgrade.getInitialValue(ctx)).visitNonNull(t, ctx);
                    }
                }
                org.openrewrite.gradle.ChangeDependency change = new org.openrewrite.gradle.ChangeDependency(
                        GROUP_ID, ARTIFACT_ID, MICROMETER_GROUP_ID, OTLP_ARTIFACT_ID, otlpVersion(micrometer), null, false, true);
                return change.getVisitor(change.getInitialValue(ctx)).visitNonNull(t, ctx);
            }
        };
    }

    @Override
    public Collection<? extends SourceFile> generate(Accumulator acc, ExecutionContext ctx) {
        if (!acc.usesNewRelic || acc.unsupported) {
            return emptyList();
        }
        List<SourceFile> generated = new ArrayList<>();
        for (Path directory : acc.gradlePropertiesDirectoriesToRaise()) {
            Path properties = directory.resolve("gradle.properties");
            if (!acc.gradlePropertiesFiles.contains(properties)) {
                PropertiesParser.builder().build()
                        .parseInputs(singletonList(Parser.Input.fromString(properties,
                                MICROMETER_VERSION_PROPERTY + "=" + MICROMETER_VERSION + "\n")), null, ctx)
                        .forEach(generated::add);
                acc.gradlePropertiesFiles.add(properties);
            }
        }
        return generated;
    }

    private static Path parent(Path path) {
        Path parent = path.getParent();
        return parent == null ? path.getFileSystem().getPath("") : parent;
    }

    static boolean needsNewerMicrometer(@Nullable String version) {
        return version == null || new LatestRelease(null).compare(null, version, "1.11.0") < 0;
    }

    /**
     * The OTLP registry's version: Micrometer's own where it's at least 1.11, and 1.12 otherwise.
     */
    private static String otlpVersion(@Nullable String micrometer) {
        return needsNewerMicrometer(micrometer) ? MICROMETER_VERSION : Objects.requireNonNull(micrometer);
    }

    private static @Nullable String micrometerVersion(MavenResolutionResult result) {
        for (Scope scope : new Scope[]{Scope.Compile, Scope.Runtime}) {
            List<ResolvedDependency> core = result.findDependencies(MICROMETER_GROUP_ID, "micrometer-core", scope);
            if (!core.isEmpty()) {
                return core.get(0).getVersion();
            }
        }
        return null;
    }

    private static @Nullable String micrometerVersion(GradleProject project) {
        for (String name : new String[]{"compileClasspath", "runtimeClasspath"}) {
            GradleDependencyConfiguration configuration = project.getConfiguration(name);
            if (configuration != null) {
                ResolvedDependency core = configuration.findResolvedDependency(MICROMETER_GROUP_ID, "micrometer-core");
                if (core != null) {
                    return core.getVersion();
                }
            }
        }
        return null;
    }

    private static boolean declaresNewRelic(Pom pom) {
        for (Dependency dependency : pom.getDependencies()) {
            if (GROUP_ID.equals(dependency.getGroupId()) && ARTIFACT_ID.equals(dependency.getArtifactId())) {
                return true;
            }
        }
        return false;
    }

    private static boolean managesNewRelic(Pom pom) {
        for (ManagedDependency dependency : pom.getDependencyManagement()) {
            if (GROUP_ID.equals(dependency.getGroupId()) && ARTIFACT_ID.equals(dependency.getArtifactId())) {
                return true;
            }
        }
        return false;
    }

    private static boolean declaresMicrometerCore(Pom pom) {
        for (Dependency dependency : pom.getDependencies()) {
            if (MICROMETER_GROUP_ID.equals(dependency.getGroupId()) && "micrometer-core".equals(dependency.getArtifactId()) &&
                dependency.getVersion() != null) {
                return true;
            }
        }
        return false;
    }

    private static boolean declaresNewRelic(GradleProject project) {
        for (GradleDependencyConfiguration configuration : project.getConfigurations()) {
            for (org.openrewrite.maven.tree.Dependency dependency : configuration.getRequested()) {
                if (GROUP_ID.equals(dependency.getGroupId()) && ARTIFACT_ID.equals(dependency.getArtifactId())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean declaresMicrometerCore(GradleProject project) {
        for (GradleDependencyConfiguration configuration : project.getConfigurations()) {
            for (org.openrewrite.maven.tree.Dependency dependency : configuration.getRequested()) {
                if (MICROMETER_GROUP_ID.equals(dependency.getGroupId()) && "micrometer-core".equals(dependency.getArtifactId()) &&
                    dependency.getVersion() != null) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean appliesSpringDependencyManagement(GradleProject project) {
        for (GradlePluginDescriptor plugin : project.getPlugins()) {
            if (SPRING_DEPENDENCY_MANAGEMENT.equals(plugin.getId())) {
                return true;
            }
        }
        return false;
    }
}
