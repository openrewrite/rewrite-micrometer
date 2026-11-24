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

import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.text.PlainText;
import org.openrewrite.tree.ParseError;
import org.openrewrite.gradle.IsBuildGradle;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradlePluginDescriptor;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.trait.GradleMultiDependency;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.maven.tree.*;
import org.openrewrite.semver.LatestRelease;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;
import java.util.*;

import static org.openrewrite.micrometer.newrelic.NewRelicTypes.*;

/**
 * What both recipes of the migration learn about a repository before either changes anything: whether its code uses
 * New Relic's registry and can all be migrated, and how its Maven and Gradle builds get the registry and Micrometer.
 * A repository is migrated only where its code and its builds both can be, so that no code refers to the OTLP
 * registry without a build declaring it.
 */
final class NewRelicRepository {

    /**
     * The newest Micrometer 1.12. {@code OtlpConfig} has {@code headers()} and {@code aggregationTemporality()} since
     * 1.11, and 1.12 is the last line whose Prometheus registry keeps the {@code io.micrometer.prometheus} package
     * that Spring Boot 2 and 3.0 to 3.2 configure.
     */
    static final String MICROMETER_VERSION = "1.12.13";

    static final String MICROMETER_GROUP_ID = "io.micrometer";
    static final String MICROMETER_CORE = "micrometer-core";
    static final String OTLP_ARTIFACT_ID = "micrometer-registry-otlp";
    static final String MICROMETER_VERSION_PROPERTY = "micrometer.version";
    private static final String SPRING_DEPENDENCY_MANAGEMENT = "io.spring.dependency-management";

    /**
     * Methods of {@code NewRelicRegistryConfig} that the migration drops from a configuration where they return a
     * constant, unless something calls them.
     */
    static final Set<String> DROPPABLE_CONFIG_METHODS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "enableAuditMode", "useLicenseKey")));

    boolean usesNewRelic;
    boolean unsupportedCode;

    /**
     * Which of {@link #DROPPABLE_CONFIG_METHODS} the repository calls on a configuration.
     */
    final Set<String> invokedConfigMethods = new HashSet<>();

    final Map<Path, MavenModule> mavenModules = new LinkedHashMap<>();
    final Map<Path, GradleBuild> gradleBuilds = new LinkedHashMap<>();
    final Set<Path> catalogsDeclaringNewRelic = new LinkedHashSet<>();
    final Set<Path> gradlePropertiesFiles = new HashSet<>();
    final Set<Path> settingsDirectories = new HashSet<>();

    /**
     * The source files that use the registry.
     */
    final Set<Path> newRelicSources = new LinkedHashSet<>();

    /**
     * Source files that refer to the registry but couldn't be parsed, so the migration can neither read nor change
     * them.
     */
    final Set<Path> unparsedNewRelicSources = new LinkedHashSet<>();

    /**
     * The directories with a pom or Gradle build file that has the model of its build, and those with one that
     * doesn't, as when it failed to parse.
     */
    final Set<Path> readBuildDirectories = new HashSet<>();
    final Map<Path, Path> unreadBuildFiles = new LinkedHashMap<>();

    private @Nullable Plan plan;

    void scan(SourceFile sourceFile, ExecutionContext ctx) {
        Path path = sourceFile.getSourcePath();
        if (sourceFile instanceof JavaSourceFile) {
            JavaSourceFile java = (JavaSourceFile) sourceFile;
            for (JavaType.Method method : java.getTypesInUse().getUsedMethods()) {
                if (DROPPABLE_CONFIG_METHODS.contains(method.getName()) &&
                    isAssignableToRegistryConfig(method.getDeclaringType())) {
                    invokedConfigMethods.add(method.getName());
                }
            }
            if (UnsupportedNewRelicUsage.usesNewRelic(java)) {
                usesNewRelic = true;
                newRelicSources.add(path);
                if (!unsupportedCode) {
                    UnsupportedNewRelicUsage unsupported = new UnsupportedNewRelicUsage();
                    unsupported.visit(java, ctx);
                    unsupportedCode = unsupported.found;
                }
            }
            Optional<GradleProject> gradle = java.getMarkers().findFirst(GradleProject.class);
            if (gradle.isPresent() && IsBuildGradle.matches(path)) {
                gradleBuilds.put(path, new GradleBuild(java, gradle.get(), ctx));
            }
        } else if (sourceFile instanceof Xml.Document) {
            sourceFile.getMarkers().findFirst(MavenResolutionResult.class)
                    .ifPresent(result -> mavenModules.put(path, new MavenModule(path, result)));
        } else if ((sourceFile instanceof ParseError || sourceFile instanceof PlainText) && isJvmSource(path)) {
            String text = sourceFile.printAll();
            if (text.contains(TELEMETRY_PACKAGE_PREFIX) || text.contains(LEGACY_REGISTRY) ||
                text.contains(LEGACY_REGISTRY_CONFIG)) {
                usesNewRelic = true;
                unparsedNewRelicSources.add(path);
            }
        }

        String fileName = path.getFileName().toString();
        if (("pom.xml".equals(fileName) || IsBuildGradle.matches(path)) && !isTestResource(path)) {
            if (mavenModules.containsKey(path) || gradleBuilds.containsKey(path)) {
                readBuildDirectories.add(parent(path));
            } else {
                unreadBuildFiles.putIfAbsent(parent(path), path);
            }
        }
        if ("gradle.properties".equals(fileName)) {
            gradlePropertiesFiles.add(path);
        } else if (fileName.startsWith("settings.gradle")) {
            settingsDirectories.add(parent(path));
        } else if (fileName.endsWith(".toml")) {
            String toml = sourceFile.printAll();
            if (toml.contains(GROUP_ID) && toml.contains(ARTIFACT_ID)) {
                catalogsDeclaringNewRelic.add(path);
            }
        }
    }

    /**
     * Whether the repository's code uses the registry and can be migrated along with its builds.
     */
    boolean migrates() {
        return usesNewRelic && !unsupportedCode && plan().buildBlocker == null;
    }

    /**
     * Why the builds of a repository that uses the registry can't be migrated, or {@code null} when they can.
     */
    @Nullable
    String buildBlocker() {
        return plan().buildBlocker;
    }

    Plan plan() {
        if (plan == null) {
            plan = usesNewRelic ? new Plan(this) : new Plan();
        }
        return plan;
    }

    /**
     * The build file of the nearest directory above a source file that has one, when that build file has no model of
     * its build.
     */
    private @Nullable Path unreadBuildOf(Path source) {
        for (Path directory = parent(source); ; directory = parent(directory)) {
            if (readBuildDirectories.contains(directory)) {
                return null;
            }
            Path unread = unreadBuildFiles.get(directory);
            if (unread != null) {
                return unread;
            }
            if (directory.toString().isEmpty()) {
                return null;
            }
        }
    }

    private static boolean isJvmSource(Path path) {
        String name = path.getFileName().toString();
        return name.endsWith(".java") || name.endsWith(".kt") || name.endsWith(".groovy");
    }

    private static boolean isTestResource(Path path) {
        String p = path.toString().replace('\\', '/');
        return p.startsWith("src/") || p.contains("/src/");
    }

    static Path parent(Path path) {
        Path parent = path.getParent();
        return parent == null ? path.getFileSystem().getPath("") : parent;
    }

    static boolean needsNewerMicrometer(String version) {
        return new LatestRelease(null).compare(null, version, "1.11.0") < 0;
    }

    private static boolean isNewRelic(@Nullable String groupId, String artifactId) {
        return GROUP_ID.equals(groupId) && ARTIFACT_ID.equals(artifactId);
    }

    private static boolean isMicrometerCore(@Nullable String groupId, String artifactId) {
        return MICROMETER_GROUP_ID.equals(groupId) && MICROMETER_CORE.equals(artifactId);
    }

    /**
     * What a pom says about the registry and Micrometer, before the migration changes anything.
     */
    static final class MavenModule {
        final Path path;
        final String coordinates;
        final @Nullable Path parent;

        final boolean requestsNewRelic;
        final boolean managesNewRelic;
        boolean resolvesNewRelic;
        boolean resolvesNewRelicDirectly;

        /**
         * The direct dependencies, as {@code groupId:artifactId}, that bring the registry in transitively.
         */
        final Set<String> bringingNewRelic = new TreeSet<>();

        final @Nullable String micrometerVersion;
        final boolean definesMicrometerVersionProperty;
        final boolean inheritsMicrometerVersionProperty;
        final boolean declaresMicrometerCoreVersion;
        final boolean micrometerCoreManaged;
        boolean otherDependenciesBringMicrometerCore;
        final boolean importsMicrometerBom;

        /**
         * The OTLP registry's version where a BOM or parent manages it.
         */
        final @Nullable String managedOtlpVersion;

        MavenModule(Path path, MavenResolutionResult result) {
            this.path = path;
            ResolvedPom pom = result.getPom();
            this.coordinates = pom.getGroupId() + ":" + pom.getArtifactId();
            this.parent = result.getParent() == null ? null : result.getParent().getPom().getRequested().getSourcePath();

            boolean requests = false;
            boolean declaresCore = false;
            for (Dependency dependency : pom.getRequested().getDependencies()) {
                requests |= isNewRelic(dependency.getGroupId(), dependency.getArtifactId());
                declaresCore |= isMicrometerCore(dependency.getGroupId(), dependency.getArtifactId()) &&
                                dependency.getVersion() != null;
            }
            this.requestsNewRelic = requests;
            this.declaresMicrometerCoreVersion = declaresCore;

            boolean manages = false;
            for (ManagedDependency managed : pom.getRequested().getDependencyManagement()) {
                manages |= isNewRelic(managed.getGroupId(), managed.getArtifactId());
            }
            this.managesNewRelic = manages;

            for (List<ResolvedDependency> dependencies : result.getDependencies().values()) {
                for (ResolvedDependency dependency : dependencies) {
                    if (dependency.getDepth() != 0) {
                        continue;
                    }
                    if (isNewRelic(dependency.getGroupId(), dependency.getArtifactId())) {
                        resolvesNewRelic = true;
                        resolvesNewRelicDirectly = true;
                        continue;
                    }
                    if (brings(dependency, GROUP_ID, ARTIFACT_ID, new HashSet<>())) {
                        resolvesNewRelic = true;
                        bringingNewRelic.add(dependency.getGroupId() + ":" + dependency.getArtifactId());
                    }
                    if (!isMicrometerCore(dependency.getGroupId(), dependency.getArtifactId()) &&
                        brings(dependency, MICROMETER_GROUP_ID, MICROMETER_CORE, new HashSet<>())) {
                        otherDependenciesBringMicrometerCore = true;
                    }
                }
            }

            String micrometer = null;
            for (Scope scope : new Scope[]{Scope.Compile, Scope.Runtime}) {
                List<ResolvedDependency> core = result.findDependencies(MICROMETER_GROUP_ID, MICROMETER_CORE, scope);
                if (!core.isEmpty()) {
                    micrometer = core.get(0).getVersion();
                    break;
                }
            }
            String managedCore = pom.getManagedVersion(MICROMETER_GROUP_ID, MICROMETER_CORE, null, null);
            this.micrometerVersion = micrometer == null ? managedCore : micrometer;
            this.micrometerCoreManaged = managedCore != null;

            this.definesMicrometerVersionProperty = pom.getRequested().getProperties().containsKey(MICROMETER_VERSION_PROPERTY);
            this.inheritsMicrometerVersionProperty = pom.getProperties().containsKey(MICROMETER_VERSION_PROPERTY);

            boolean importsBom = false;
            for (ResolvedManagedDependency managed : pom.getDependencyManagement()) {
                if (MICROMETER_GROUP_ID.equals(managed.getGroupId()) && MICROMETER_CORE.equals(managed.getArtifactId())) {
                    ResolvedGroupArtifactVersion bom = managed.getBomGav();
                    importsBom = bom != null && MICROMETER_GROUP_ID.equals(bom.getGroupId()) &&
                                 "micrometer-bom".equals(bom.getArtifactId());
                    break;
                }
            }
            this.importsMicrometerBom = importsBom;
            this.managedOtlpVersion = pom.getManagedVersion(MICROMETER_GROUP_ID, OTLP_ARTIFACT_ID, null, null);
        }

        static boolean brings(ResolvedDependency dependency, String groupId, String artifactId,
                                      Set<ResolvedGroupArtifactVersion> seen) {
            for (ResolvedDependency transitive : dependency.getDependencies()) {
                if (groupId.equals(transitive.getGroupId()) && artifactId.equals(transitive.getArtifactId())) {
                    return true;
                }
                if (seen.add(transitive.getGav()) && brings(transitive, groupId, artifactId, seen)) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * What a Gradle build file and its project say about the registry and Micrometer, before the migration changes
     * anything.
     */
    static final class GradleBuild {
        final Path path;
        final String project;

        /**
         * How many declarations of the registry the build file has where the migration can change them.
         */
        int newRelicDeclarations;
        boolean declaresMicrometerCoreVersion;

        final String coordinates;
        final boolean requestsNewRelic;
        final boolean resolvesNewRelic;

        /**
         * The direct dependencies, as {@code groupId:artifactId}, that bring the registry in transitively.
         */
        final Set<String> bringingNewRelic = new TreeSet<>();

        final @Nullable String micrometerVersion;
        final boolean appliesDependencyManagement;

        GradleBuild(JavaSourceFile build, GradleProject project, ExecutionContext ctx) {
            this.path = build.getSourcePath();
            this.project = project.getPath();

            GradleMultiDependency.matcher().groupId(GROUP_ID).artifactId(ARTIFACT_ID)
                    .asVisitor((multi, b) -> {
                        multi.forEach(dependency -> newRelicDeclarations++);
                        return multi.getTree();
                    }).visit(build, ctx);
            GradleMultiDependency.matcher().groupId(MICROMETER_GROUP_ID).artifactId(MICROMETER_CORE)
                    .asVisitor((multi, b) -> {
                        multi.forEach(dependency -> declaresMicrometerCoreVersion |= dependency.getDeclaredVersion() != null);
                        return multi.getTree();
                    }).visit(build, ctx);

            boolean requests = false;
            boolean resolves = false;
            for (GradleDependencyConfiguration configuration : project.getConfigurations()) {
                for (Dependency dependency : configuration.getRequested()) {
                    requests |= isNewRelic(dependency.getGroupId(), dependency.getArtifactId());
                }
                resolves |= configuration.findResolvedDependency(GROUP_ID, ARTIFACT_ID) != null;
            }
            this.requestsNewRelic = requests;
            this.resolvesNewRelic = resolves;
            this.coordinates = project.getGroup() + ":" + project.getName();
            if (resolves) {
                for (String name : new String[]{"compileClasspath", "runtimeClasspath"}) {
                    GradleDependencyConfiguration configuration = project.getConfiguration(name);
                    if (configuration == null) {
                        continue;
                    }
                    for (ResolvedDependency dependency : configuration.getDirectResolved()) {
                        if (!isNewRelic(dependency.getGroupId(), dependency.getArtifactId()) &&
                            MavenModule.brings(dependency, GROUP_ID, ARTIFACT_ID, new HashSet<>())) {
                            bringingNewRelic.add(dependency.getGroupId() + ":" + dependency.getArtifactId());
                        }
                    }
                }
            }

            String micrometer = null;
            for (String name : new String[]{"compileClasspath", "runtimeClasspath"}) {
                GradleDependencyConfiguration configuration = project.getConfiguration(name);
                ResolvedDependency core = configuration == null ? null :
                        configuration.findResolvedDependency(MICROMETER_GROUP_ID, MICROMETER_CORE);
                if (core != null) {
                    micrometer = core.getVersion();
                    break;
                }
            }
            this.micrometerVersion = micrometer;

            boolean dependencyManagement = false;
            for (GradlePluginDescriptor plugin : project.getPlugins()) {
                dependencyManagement |= SPRING_DEPENDENCY_MANAGEMENT.equals(plugin.getId());
            }
            this.appliesDependencyManagement = dependencyManagement;
        }

        /**
         * Whether this build's declarations reach the project at a Gradle project path, as the root build's do
         * through {@code subprojects} or {@code allprojects}.
         */
        boolean reaches(String otherProject) {
            return project.equals(otherProject) || ":".equals(project) ||
                   otherProject.startsWith(project + ":");
        }
    }

    /**
     * The change to the registry dependency of one pom or Gradle build file.
     */
    static final class Change {
        /**
         * The OTLP registry's version, or {@code null} where a BOM manages it.
         */
        final @Nullable String otlpVersion;

        /**
         * Whether a declaration without a version gets one, since what manages the registry's version is outside the
         * repository and won't manage the OTLP registry.
         */
        final boolean declareVersion;

        Change(@Nullable String otlpVersion, boolean declareVersion) {
            this.otlpVersion = otlpVersion;
            this.declareVersion = declareVersion;
        }
    }

    /**
     * How the migration changes each build of a repository that uses the registry, or why it can't.
     */
    static final class Plan {
        @Nullable
        String buildBlocker;

        final Map<Path, Change> changes = new HashMap<>();

        /**
         * The poms and Gradle build files whose own {@code micrometer-core} declaration gets the newer version.
         */
        final Set<Path> micrometerCoreRaises = new LinkedHashSet<>();

        /**
         * The poms that get the {@code micrometer.version} property Spring Boot's dependency management reads.
         */
        final Set<Path> micrometerVersionProperties = new LinkedHashSet<>();

        /**
         * The directories whose {@code gradle.properties} gets the {@code micrometer.version} property.
         */
        final Set<Path> gradlePropertiesDirectories = new LinkedHashSet<>();

        Plan() {
        }

        Plan(NewRelicRepository repository) {
            planMaven(repository);
            planGradle(repository);
            for (Path catalog : repository.catalogsDeclaringNewRelic) {
                block("`" + catalog + "` declares the registry in a version catalog");
            }
            for (Path source : repository.newRelicSources) {
                Path unread = repository.unreadBuildOf(source);
                if (unread != null) {
                    block("`" + unread + "`, which builds `" + source + "`, couldn't be read as a Maven or Gradle build");
                }
            }
            for (Path unparsed : repository.unparsedNewRelicSources) {
                block("`" + unparsed + "` refers to the registry but couldn't be parsed");
            }
            if (repository.mavenModules.isEmpty() && repository.gradleBuilds.isEmpty()) {
                block("the repository has no Maven or Gradle build whose dependencies the migration can change");
                return;
            }
            boolean declared = false;
            for (MavenModule module : repository.mavenModules.values()) {
                declared |= module.requestsNewRelic;
            }
            for (GradleBuild build : repository.gradleBuilds.values()) {
                declared |= build.newRelicDeclarations > 0;
            }
            if (!declared) {
                block("no Maven or Gradle build in the repository declares `" + GROUP_ID + ":" + ARTIFACT_ID + "`");
            }
        }

        private void block(String reason) {
            if (buildBlocker == null) {
                buildBlocker = reason;
            }
        }

        private void planMaven(NewRelicRepository repository) {
            Map<Path, MavenModule> modules = repository.mavenModules;
            Set<String> moduleCoordinates = new HashSet<>();
            for (MavenModule module : modules.values()) {
                moduleCoordinates.add(module.coordinates);
            }

            for (MavenModule module : modules.values()) {
                if (module.resolvesNewRelicDirectly && !declaredByItselfOrAncestor(module, modules)) {
                    block("`" + module.path + "` inherits the registry from a parent outside the repository");
                } else if (module.resolvesNewRelic && !module.resolvesNewRelicDirectly) {
                    for (String bringing : module.bringingNewRelic) {
                        if (!moduleCoordinates.contains(bringing)) {
                            block("`" + module.path + "` gets the registry through `" + bringing + "`, from outside the repository");
                        }
                    }
                }
            }

            String highest = null;
            List<MavenModule> withoutMicrometer = new ArrayList<>();
            for (MavenModule module : modules.values()) {
                // A module that gets the registry from another module in the repository needs the same Micrometer
                boolean swaps = module.requestsNewRelic || module.managesNewRelic;
                if (!swaps && !module.resolvesNewRelic) {
                    continue;
                }
                boolean declareVersion = module.requestsNewRelic && !managedByItselfOrAncestor(module, modules);
                String micrometer = module.micrometerVersion;
                if (micrometer == null) {
                    if (swaps) {
                        withoutMicrometer.add(module);
                    }
                    continue;
                }
                String otlpVersion;
                if (!needsNewerMicrometer(micrometer)) {
                    // A BOM that manages the OTLP registry in another version than the Micrometer the project
                    // resolves, such as one whose micrometer-core the project overrides, doesn't decide it
                    otlpVersion = micrometer.equals(module.managedOtlpVersion) ? null : micrometer;
                } else {
                    MavenModule target = micrometerVersionPropertyTarget(module, modules);
                    if (target != null) {
                        micrometerVersionProperties.add(target.path);
                        // Spring Boot 2.2 and later import micrometer-bom in the version of that property, and every
                        // micrometer-bom since 1.9 manages the OTLP registry
                        otlpVersion = module.importsMicrometerBom ? null : MICROMETER_VERSION;
                    } else if (module.declaresMicrometerCoreVersion) {
                        micrometerCoreRaises.add(module.path);
                        otlpVersion = MICROMETER_VERSION;
                    } else if (!module.micrometerCoreManaged && (!swaps || !module.otherDependenciesBringMicrometerCore)) {
                        // The OTLP registry brings Micrometer in its own version
                        otlpVersion = MICROMETER_VERSION;
                    } else {
                        block("`" + module.path + "` resolves Micrometer " + micrometer + ", and has neither a `" +
                              MICROMETER_VERSION_PROPERTY + "` property nor a `micrometer-core` dependency to raise it to " +
                              MICROMETER_VERSION + " with");
                        continue;
                    }
                }
                if (swaps) {
                    highest = highest(highest, needsNewerMicrometer(micrometer) ? MICROMETER_VERSION : micrometer);
                    changes.put(module.path, new Change(otlpVersion, declareVersion && otlpVersion != null));
                }
            }
            for (MavenModule module : withoutMicrometer) {
                // A parent that manages the registry for its modules gets the version they need
                changes.put(module.path, new Change(highest == null ? MICROMETER_VERSION : highest,
                        module.requestsNewRelic && !managedByItselfOrAncestor(module, modules)));
            }
        }

        private static boolean managedByItselfOrAncestor(MavenModule module, Map<Path, MavenModule> modules) {
            Set<Path> seen = new HashSet<>();
            for (MavenModule m = module; m != null && seen.add(m.path); m = m.parent == null ? null : modules.get(m.parent)) {
                if (m.managesNewRelic) {
                    return true;
                }
            }
            return false;
        }

        private static boolean declaredByItselfOrAncestor(MavenModule module, Map<Path, MavenModule> modules) {
            Set<Path> seen = new HashSet<>();
            for (MavenModule m = module; m != null && seen.add(m.path); m = m.parent == null ? null : modules.get(m.parent)) {
                if (m.requestsNewRelic) {
                    return true;
                }
            }
            return false;
        }

        /**
         * The pom whose {@code micrometer.version} decides the module's Micrometer: the nearest one in the repository
         * that defines the property, or else the topmost in the repository that inherits it from a parent such as
         * Spring Boot's, so that every module under that parent moves to the same Micrometer.
         */
        private static @Nullable MavenModule micrometerVersionPropertyTarget(MavenModule module, Map<Path, MavenModule> modules) {
            MavenModule topmost = null;
            Set<Path> seen = new HashSet<>();
            for (MavenModule m = module; m != null && seen.add(m.path); m = m.parent == null ? null : modules.get(m.parent)) {
                if (m.definesMicrometerVersionProperty) {
                    return m;
                }
                if (!m.inheritsMicrometerVersionProperty) {
                    break;
                }
                topmost = m;
            }
            return topmost;
        }

        private void planGradle(NewRelicRepository repository) {
            Collection<GradleBuild> builds = repository.gradleBuilds.values();
            boolean anyRequests = false;
            Set<String> projectCoordinates = new HashSet<>();
            for (GradleBuild build : builds) {
                anyRequests |= build.requestsNewRelic;
                projectCoordinates.add(build.coordinates);
            }
            for (GradleBuild build : builds) {
                if (build.requestsNewRelic) {
                    boolean reached = false;
                    for (GradleBuild declaring : builds) {
                        reached |= declaring.newRelicDeclarations > 0 && declaring.reaches(build.project);
                    }
                    if (!reached) {
                        block("`" + build.path + "` gets the registry from a declaration the migration can't change, " +
                              "such as one in a version catalog or a convention plugin");
                    }
                } else if (build.resolvesNewRelic) {
                    for (String bringing : build.bringingNewRelic) {
                        if (!projectCoordinates.contains(bringing)) {
                            block("`" + build.path + "` gets the registry through `" + bringing + "`, from outside the repository");
                        }
                    }
                    if (build.bringingNewRelic.isEmpty() && !anyRequests) {
                        block("`" + build.path + "` gets the registry from outside the repository");
                    }
                }
            }

            for (GradleBuild build : builds) {
                if (build.newRelicDeclarations == 0) {
                    continue;
                }
                String micrometer = null;
                boolean raise = false;
                for (GradleBuild reached : builds) {
                    if ((reached == build || reached.requestsNewRelic && build.reaches(reached.project)) &&
                        reached.micrometerVersion != null) {
                        raise |= needsNewerMicrometer(reached.micrometerVersion);
                        micrometer = highest(micrometer, reached.micrometerVersion);
                    }
                }
                if (micrometer == null) {
                    block("`" + build.path + "` declares the registry for projects whose Micrometer the migration can't see, " +
                          "such as ones without a build file of their own");
                    continue;
                }
                changes.put(build.path, new Change(raise ? MICROMETER_VERSION : micrometer, false));
            }

            // Every project that gets the registry, by declaring it or from another project, moves to a Micrometer
            // the OTLP registry works with
            for (GradleBuild build : builds) {
                if (!build.resolvesNewRelic || build.micrometerVersion == null ||
                    !needsNewerMicrometer(build.micrometerVersion)) {
                    continue;
                }
                if (build.declaresMicrometerCoreVersion) {
                    micrometerCoreRaises.add(build.path);
                } else if (build.appliesDependencyManagement) {
                    gradlePropertiesDirectories.add(rootDirectory(build.path, repository.settingsDirectories));
                }
            }
        }

        /**
         * The directory of the settings file of the build a build file belongs to, or the build file's own directory
         * where the repository has no settings file above it.
         */
        private static Path rootDirectory(Path buildFile, Set<Path> settingsDirectories) {
            Path directory = parent(buildFile);
            for (Path d = directory; ; d = parent(d)) {
                if (settingsDirectories.contains(d)) {
                    return d;
                }
                if (d.toString().isEmpty()) {
                    return directory;
                }
            }
        }

        private static String highest(@Nullable String a, String b) {
            return a == null || new LatestRelease(null).compare(null, a, b) < 0 ? b : a;
        }
    }
}
