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
import org.openrewrite.groovy.tree.G;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.maven.tree.*;
import org.openrewrite.quark.Quark;
import org.openrewrite.semver.LatestRelease;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import static java.util.Collections.emptyList;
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
     * Source files in a JVM language that weren't read at all, such as Scala, so the migration can't tell whether
     * they use the registry.
     */
    final Set<Path> unreadSources = new LinkedHashSet<>();

    /**
     * The sources that build a registry somewhere other than in a {@code @Bean} method that returns it.
     */
    final Set<Path> sourcesBuildingRegistryOutsideBean = new LinkedHashSet<>();

    /**
     * The types the repository's Java sources declare, and the classes and interfaces its Java sources use that
     * implement {@code NewRelicRegistryConfig}, with every one between them and it. A configuration class from outside
     * the repository can't be migrated along with the code that uses it.
     */
    final Set<String> declaredTypes = new HashSet<>();
    final Set<String> configurationTypes = new LinkedHashSet<>();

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
            boolean namesRegistry = false;
            if (java instanceof J.CompilationUnit) {
                AtomicBoolean names = new AtomicBoolean();
                new JavaIsoVisitor<Set<String>>() {
                    @Override
                    public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, Set<String> declared) {
                        if (classDecl.getType() != null) {
                            declared.add(classDecl.getType().getFullyQualifiedName());
                        }
                        return super.visitClassDeclaration(classDecl, declared);
                    }

                    @Override
                    public J.Literal visitLiteral(J.Literal literal, Set<String> declared) {
                        if (literal.getValue() instanceof String && otlpTypeNamed((String) literal.getValue()) != null) {
                            names.set(true);
                        }
                        return literal;
                    }
                }.visit(java, declaredTypes);
                namesRegistry = names.get();
            }
            for (JavaType type : java.getTypesInUse().getTypesInUse()) {
                if (type instanceof JavaType.FullyQualified) {
                    addConfigurationTypes((JavaType.FullyQualified) type, new HashSet<>());
                }
            }
            if (UnsupportedNewRelicUsage.usesNewRelic(java) || namesRegistry) {
                usesNewRelic = true;
                newRelicSources.add(path);
                if (!unsupportedCode) {
                    UnsupportedNewRelicUsage unsupported = new UnsupportedNewRelicUsage();
                    unsupported.visit(java, ctx);
                    unsupportedCode = unsupported.found;
                    if (unsupported.registryOutsideBean) {
                        sourcesBuildingRegistryOutsideBean.add(path);
                    }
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
        } else if (sourceFile instanceof Quark && isJvmSource(path) && !isParsedLanguage(path)) {
            // Code in a language the migration doesn't read, which may use the registry
            usesNewRelic = true;
            unreadSources.add(path);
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
     * Whether the Maven module or Gradle project of a source file has Spring Boot 3's actuator, which sets up an OTLP
     * registry of its own once the OTLP registry is on the classpath, unless a bean has that registry's type.
     */
    private boolean bootConfiguresOtlp(Path source) {
        for (Path directory = parent(source); ; directory = parent(directory)) {
            MavenModule module = mavenModules.get(directory.resolve("pom.xml"));
            if (module != null) {
                return module.bootConfiguresOtlp;
            }
            for (String buildFile : new String[]{"build.gradle", "build.gradle.kts"}) {
                GradleBuild build = gradleBuilds.get(directory.resolve(buildFile));
                if (build != null) {
                    return build.bootConfiguresOtlp;
                }
            }
            if (directory.toString().isEmpty()) {
                return false;
            }
        }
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

    /**
     * Adds a type the repository uses and every type between it and {@code NewRelicRegistryConfig}, where it
     * implements that.
     */
    private void addConfigurationTypes(JavaType.@Nullable FullyQualified type, Set<String> seen) {
        if (type == null || isNewRelicTypeName(type.getFullyQualifiedName()) ||
            !isAssignableToRegistryConfig(type) || !seen.add(type.getFullyQualifiedName())) {
            return;
        }
        if (!ANONYMOUS_CLASS.matcher(type.getFullyQualifiedName()).find()) {
            configurationTypes.add(type.getFullyQualifiedName());
        }
        addConfigurationTypes(type.getSupertype(), seen);
        for (JavaType.FullyQualified anInterface : type.getInterfaces()) {
            addConfigurationTypes(anInterface, seen);
        }
    }

    private static final Pattern ANONYMOUS_CLASS = Pattern.compile("\\$\\d");

    private static boolean isJvmSource(Path path) {
        String name = path.getFileName().toString();
        return isParsedLanguage(path) || name.endsWith(".scala") || name.endsWith(".sc") ||
               name.endsWith(".clj") || name.endsWith(".cljc");
    }

    private static boolean isParsedLanguage(Path path) {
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

    private static final String MICROMETER_VERSION_REFERENCE = "${" + MICROMETER_VERSION_PROPERTY + "}";
    private static final String PROMETHEUS_REGISTRY = "micrometer-registry-prometheus";
    private static final String SPRING_BOOT_GROUP_ID = "org.springframework.boot";
    private static final String ACTUATOR_AUTOCONFIGURE = "spring-boot-actuator-autoconfigure";
    private static final String[] PROMETHEUS_CLIENT_PROPERTIES = {"prometheus-client.version", "prometheus-pushgateway.version"};

    /**
     * Gradle methods that pin a version over the one a declaration asks for.
     */
    private static final Set<String> PINNING_METHODS = new HashSet<>(Arrays.asList("enforcedPlatform", "strictly", "force"));

    /**
     * What a Gradle build file sets {@code micrometer.version} to, where this assignment or call sets it as an extra
     * property: {@code ext['micrometer.version'] = ..}, {@code ext.set('micrometer.version', ..)}, or Kotlin's
     * {@code extra["micrometer.version"] = ..} and {@code extra.set("micrometer.version", ..)}.
     */
    static @Nullable Expression micrometerVersionExtra(J tree) {
        if (tree instanceof J.Assignment) {
            J.Assignment assignment = (J.Assignment) tree;
            Expression variable = assignment.getVariable();
            // Groovy reads the index as a binary access operator, Kotlin as a call of the indexed get
            Expression index = variable instanceof J.ArrayAccess ? ((J.ArrayAccess) variable).getDimension().getIndex() :
                    variable instanceof G.Binary && ((G.Binary) variable).getOperator() == G.Binary.Type.Access ?
                            ((G.Binary) variable).getRight() :
                    variable instanceof J.MethodInvocation && ((J.MethodInvocation) variable).getArguments().size() == 1 ?
                            ((J.MethodInvocation) variable).getArguments().get(0) : null;
            if (index != null && isMicrometerVersionName(index)) {
                return assignment.getAssignment();
            }
        } else if (tree instanceof J.MethodInvocation) {
            J.MethodInvocation method = (J.MethodInvocation) tree;
            if ("set".equals(method.getSimpleName()) && method.getArguments().size() == 2 &&
                isMicrometerVersionName(method.getArguments().get(0))) {
                return method.getArguments().get(1);
            }
        }
        return null;
    }

    private static boolean isMicrometerVersionName(Expression expression) {
        return expression instanceof J.Literal && MICROMETER_VERSION_PROPERTY.equals(((J.Literal) expression).getValue());
    }

    static boolean needsNewerMicrometer(String version) {
        return isOlder(version, "1.11.0");
    }

    static boolean isOlder(String version, String than) {
        return new LatestRelease(null).compare(null, version, than) < 0;
    }

    /**
     * Micrometer's artifacts a build file declares in a version of its own that is older than the one the migration
     * raises Micrometer to.
     */
    private static Set<String> olderPinnedArtifacts(Set<String> pinned, Map<String, String> resolved) {
        Set<String> older = new TreeSet<>();
        for (String artifactId : pinned) {
            String version = resolved.get(artifactId);
            if (version != null && isOlder(version, MICROMETER_VERSION)) {
                older.add(artifactId);
            }
        }
        return older;
    }

    /**
     * The Prometheus client {@code micrometer-registry-prometheus} {@value #MICROMETER_VERSION} is built against.
     * Spring Boot 2.5 and older manage one without the exemplars it uses.
     */
    static final String PROMETHEUS_CLIENT_VERSION = "0.16.0";
    private static final String PROMETHEUS_GROUP_ID = "io.prometheus";

    /**
     * Micrometer's artifacts that {@code micrometer-core} brings itself, so that they follow it where nothing else
     * decides their version.
     */
    private static final Set<String> BROUGHT_BY_MICROMETER_CORE = new HashSet<>(Arrays.asList(
            "micrometer-commons", "micrometer-observation"));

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
         * Whether the pom's own {@code micrometer-core} declaration takes its version from {@code micrometer.version}.
         */
        final boolean micrometerCoreVersionFollowsProperty;

        /**
         * Micrometer's other artifacts the module resolves, but the OTLP registry, with their versions; those a BOM
         * or parent manages, those that follow {@code micrometer.version}, and those the pom declares in a version
         * of its own.
         */
        final Map<String, String> micrometerArtifacts = new TreeMap<>();
        final Set<String> managedMicrometerArtifacts = new HashSet<>();
        final Set<String> micrometerArtifactsFollowingProperty = new HashSet<>();
        final Set<String> pinnedMicrometerArtifacts = new HashSet<>();

        /**
         * The Prometheus client of a module with Micrometer's Prometheus registry where something other than that
         * registry sets its version, such as Spring Boot 2.5's dependency management, and the property of Spring
         * Boot's dependency management that sets it. A client only the registry brings follows Micrometer.
         */
        final @Nullable String prometheusClientVersion;
        final @Nullable String prometheusClientProperty;

        final boolean bootConfiguresOtlp;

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
            boolean coreFollowsProperty = false;
            for (Dependency dependency : pom.getRequested().getDependencies()) {
                requests |= isNewRelic(dependency.getGroupId(), dependency.getArtifactId());
                String version = dependency.getVersion() == null ? null : dependency.getVersion().trim();
                if (isMicrometerCore(dependency.getGroupId(), dependency.getArtifactId()) && version != null) {
                    declaresCore = true;
                    coreFollowsProperty = MICROMETER_VERSION_REFERENCE.equals(version);
                } else if (MICROMETER_GROUP_ID.equals(dependency.getGroupId()) && version != null &&
                           !MICROMETER_VERSION_REFERENCE.equals(version)) {
                    pinnedMicrometerArtifacts.add(dependency.getArtifactId());
                }
            }
            this.requestsNewRelic = requests;
            this.declaresMicrometerCoreVersion = declaresCore;
            this.micrometerCoreVersionFollowsProperty = coreFollowsProperty;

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
                        // It brings the OTLP registry, and Micrometer in its version, once that is migrated too
                        resolvesNewRelic = true;
                        bringingNewRelic.add(dependency.getGroupId() + ":" + dependency.getArtifactId());
                    } else if (!isMicrometerCore(dependency.getGroupId(), dependency.getArtifactId()) &&
                               brings(dependency, MICROMETER_GROUP_ID, MICROMETER_CORE, new HashSet<>())) {
                        otherDependenciesBringMicrometerCore = true;
                    }
                }
            }

            String prometheusClient = null;
            boolean prometheusRegistry = false;
            for (Scope scope : new Scope[]{Scope.Compile, Scope.Runtime}) {
                for (ResolvedDependency dependency : result.getDependencies().getOrDefault(scope, emptyList())) {
                    if (MICROMETER_GROUP_ID.equals(dependency.getGroupId()) &&
                        !MICROMETER_CORE.equals(dependency.getArtifactId()) &&
                        !OTLP_ARTIFACT_ID.equals(dependency.getArtifactId())) {
                        micrometerArtifacts.putIfAbsent(dependency.getArtifactId(), dependency.getVersion());
                        prometheusRegistry |= PROMETHEUS_REGISTRY.equals(dependency.getArtifactId());
                    } else if (PROMETHEUS_GROUP_ID.equals(dependency.getGroupId()) && "simpleclient".equals(dependency.getArtifactId()) &&
                               prometheusClient == null) {
                        prometheusClient = dependency.getVersion();
                    }
                }
            }
            // Managed, or declared nearer than the registry declares it
            boolean prometheusClientSet = pom.getManagedVersion(PROMETHEUS_GROUP_ID, "simpleclient", null, null) != null;
            for (Dependency requested : pom.getRequestedDependencies()) {
                prometheusClientSet |= PROMETHEUS_GROUP_ID.equals(requested.getGroupId()) &&
                                       requested.getArtifactId().startsWith("simpleclient");
            }
            this.prometheusClientVersion = prometheusRegistry && prometheusClientSet ? prometheusClient : null;
            boolean bootOtlp = false;
            for (Scope scope : new Scope[]{Scope.Compile, Scope.Runtime}) {
                for (ResolvedDependency actuator : result.findDependencies(SPRING_BOOT_GROUP_ID, ACTUATOR_AUTOCONFIGURE, scope)) {
                    bootOtlp |= !isOlder(actuator.getVersion(), "3.0.0");
                }
            }
            this.bootConfiguresOtlp = bootOtlp;
            String prometheusProperty = null;
            for (String property : PROMETHEUS_CLIENT_PROPERTIES) {
                if (prometheusClientVersion != null && prometheusClientVersion.equals(pom.getProperties().get(property))) {
                    prometheusProperty = property;
                }
            }
            this.prometheusClientProperty = prometheusProperty;
            for (ResolvedManagedDependency managed : pom.getDependencyManagement()) {
                if (MICROMETER_GROUP_ID.equals(managed.getGroupId())) {
                    managedMicrometerArtifacts.add(managed.getArtifactId());
                    ResolvedGroupArtifactVersion bom = managed.getBomGav();
                    if (bom != null && MICROMETER_GROUP_ID.equals(bom.getGroupId()) && "micrometer-bom".equals(bom.getArtifactId()) ||
                        MICROMETER_VERSION_REFERENCE.equals(managed.getRequested().getVersion())) {
                        micrometerArtifactsFollowingProperty.add(managed.getArtifactId());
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

        /**
         * One of Micrometer's other artifacts that would stay older than the Micrometer the migration raises the
         * module to, through {@code micrometer.version} or else through {@code micrometer-core} or the OTLP
         * registry's own version, as {@code groupId:artifactId version}, or {@code null} when none would.
         */
        @Nullable
        String laggingMicrometerArtifact(boolean throughProperty) {
            for (Map.Entry<String, String> artifact : micrometerArtifacts.entrySet()) {
                String artifactId = artifact.getKey();
                if (!isOlder(artifact.getValue(), MICROMETER_VERSION)) {
                    continue;
                }
                boolean followsCore = BROUGHT_BY_MICROMETER_CORE.contains(artifactId) &&
                                      !managedMicrometerArtifacts.contains(artifactId);
                // One the pom declares in a version of its own gets the newer version there
                boolean stays = !pinnedMicrometerArtifacts.contains(artifactId) && (throughProperty ?
                        !micrometerArtifactsFollowingProperty.contains(artifactId) && !followsCore :
                        !followsCore);
                if (stays) {
                    return MICROMETER_GROUP_ID + ":" + artifactId + " " + artifact.getValue();
                }
            }
            return null;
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

        /**
         * Whether the build file pins versions in a way that wins over the version the migration declares, as
         * {@code enforcedPlatform}, {@code strictly} and {@code force} do.
         */
        boolean pinsVersions;

        /**
         * Whether the build file sets {@code micrometer.version} as an extra property, such as
         * {@code ext['micrometer.version'] = '1.10.13'}, which wins over {@code gradle.properties}, and whether it
         * sets it to something other than a string the migration can change.
         */
        boolean setsMicrometerVersionExtra;
        boolean setsMicrometerVersionExtraToExpression;

        /**
         * Micrometer's other artifacts the project resolves, but the OTLP registry, with their versions, and those the
         * build file declares in a version of its own.
         */
        final Map<String, String> micrometerArtifacts = new TreeMap<>();
        final Set<String> pinnedMicrometerArtifacts = new HashSet<>();

        final @Nullable String springBootVersion;
        final @Nullable String prometheusClientVersion;
        final boolean bootConfiguresOtlp;

        GradleBuild(JavaSourceFile build, GradleProject project, ExecutionContext ctx) {
            this.path = build.getSourcePath();
            this.project = project.getPath();
            new JavaIsoVisitor<Integer>() {
                @Override
                public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                    pinsVersions |= PINNING_METHODS.contains(method.getSimpleName());
                    noteMicrometerVersionExtra(micrometerVersionExtra(method));
                    return super.visitMethodInvocation(method, p);
                }

                @Override
                public J.Assignment visitAssignment(J.Assignment assignment, Integer p) {
                    Expression variable = assignment.getVariable();
                    String name = variable instanceof J.Identifier ? ((J.Identifier) variable).getSimpleName() :
                            variable instanceof J.FieldAccess ? ((J.FieldAccess) variable).getSimpleName() : null;
                    pinsVersions |= "force".equals(name) || "isForce".equals(name);
                    noteMicrometerVersionExtra(micrometerVersionExtra(assignment));
                    return super.visitAssignment(assignment, p);
                }
            }.visit(build, 0);
            GradleMultiDependency.matcher().groupId(MICROMETER_GROUP_ID)
                    .asVisitor((multi, b) -> {
                        multi.forEach(dependency -> {
                            if (dependency.getDeclaredVersion() != null &&
                                !MICROMETER_CORE.equals(dependency.getDeclaredArtifactId())) {
                                pinnedMicrometerArtifacts.add(dependency.getDeclaredArtifactId());
                            }
                        });
                        return multi.getTree();
                    }).visit(build, ctx);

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
            String springBoot = null;
            String prometheusClient = null;
            boolean prometheusRegistry = false;
            boolean bootOtlp = false;
            for (String name : new String[]{"compileClasspath", "runtimeClasspath"}) {
                GradleDependencyConfiguration configuration = project.getConfiguration(name);
                if (configuration == null) {
                    continue;
                }
                ResolvedDependency core = configuration.findResolvedDependency(MICROMETER_GROUP_ID, MICROMETER_CORE);
                if (core != null && micrometer == null) {
                    micrometer = core.getVersion();
                }
                ResolvedDependency boot = configuration.findResolvedDependency(SPRING_BOOT_GROUP_ID, "spring-boot");
                if (boot != null && springBoot == null) {
                    springBoot = boot.getVersion();
                }
                ResolvedDependency actuator = configuration.findResolvedDependency(SPRING_BOOT_GROUP_ID, ACTUATOR_AUTOCONFIGURE);
                bootOtlp |= actuator != null && !isOlder(actuator.getVersion(), "3.0.0");
                ResolvedDependency client = configuration.findResolvedDependency(PROMETHEUS_GROUP_ID, "simpleclient");
                if (client != null && prometheusClient == null) {
                    prometheusClient = client.getVersion();
                }
                for (ResolvedDependency dependency : configuration.getResolved()) {
                    if (MICROMETER_GROUP_ID.equals(dependency.getGroupId()) &&
                        !MICROMETER_CORE.equals(dependency.getArtifactId()) &&
                        !OTLP_ARTIFACT_ID.equals(dependency.getArtifactId())) {
                        micrometerArtifacts.putIfAbsent(dependency.getArtifactId(), dependency.getVersion());
                        prometheusRegistry |= PROMETHEUS_REGISTRY.equals(dependency.getArtifactId());
                    }
                }
            }
            this.micrometerVersion = micrometer;
            this.springBootVersion = springBoot;
            this.bootConfiguresOtlp = bootOtlp;

            boolean dependencyManagement = false;
            for (GradlePluginDescriptor plugin : project.getPlugins()) {
                dependencyManagement |= SPRING_DEPENDENCY_MANAGEMENT.equals(plugin.getId());
            }
            this.appliesDependencyManagement = dependencyManagement;
            // Gradle takes the highest version of the client that anything asks for, so the client follows
            // Micrometer's Prometheus registry unless Spring's dependency management sets it, as it does from
            // Spring Boot 2.5 on
            boolean prometheusClientManaged = dependencyManagement &&
                                              !(springBoot != null && springBoot.startsWith("2.") && isOlder(springBoot, "2.5.0"));
            this.prometheusClientVersion = prometheusRegistry && prometheusClientManaged ? prometheusClient : null;
        }

        private void noteMicrometerVersionExtra(@Nullable Expression value) {
            if (value != null) {
                setsMicrometerVersionExtra = true;
                setsMicrometerVersionExtraToExpression |= !(value instanceof J.Literal) ||
                                                          !(((J.Literal) value).getValue() instanceof String);
            }
        }

        /**
         * One of Micrometer's other artifacts that would stay older than the Micrometer the migration raises the
         * project to, through {@code micrometer.version} and Spring's dependency management or else through
         * {@code micrometer-core} or the OTLP registry's own version, or {@code null} when none would.
         */
        @Nullable
        String laggingMicrometerArtifact(boolean throughProperty) {
            for (Map.Entry<String, String> artifact : micrometerArtifacts.entrySet()) {
                String artifactId = artifact.getKey();
                // Gradle takes the highest version each artifact is asked for, so those micrometer-core brings follow
                // it, and one the build file declares in a version of its own gets the newer version there
                if (isOlder(artifact.getValue(), MICROMETER_VERSION) && !pinnedMicrometerArtifacts.contains(artifactId) &&
                    !throughProperty && !BROUGHT_BY_MICROMETER_CORE.contains(artifactId)) {
                    return MICROMETER_GROUP_ID + ":" + artifactId + " " + artifact.getValue();
                }
            }
            return null;
        }

        /**
         * The property of Spring Boot's dependency management that sets the Prometheus client, which it names
         * {@code prometheus-pushgateway.version} until 2.5, or {@code null} for a project without Spring Boot 2.
         */
        @Nullable
        String prometheusClientProperty() {
            if (springBootVersion == null || !springBootVersion.startsWith("2.")) {
                return null;
            }
            return isOlder(springBootVersion, "2.6.0") ? "prometheus-pushgateway.version" : "prometheus-client.version";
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
         * The poms and Gradle build files whose own declarations of Micrometer's artifacts, such as
         * {@code micrometer-core}, get the newer version.
         */
        final Map<Path, Set<String>> micrometerRaises = new LinkedHashMap<>();

        /**
         * The poms that get properties Spring Boot's dependency management reads, such as {@code micrometer.version},
         * with their new values.
         */
        final Map<Path, Map<String, String>> pomProperties = new LinkedHashMap<>();

        /**
         * The directories whose {@code gradle.properties} gets such properties, with their new values.
         */
        final Map<Path, Map<String, String>> gradleProperties = new LinkedHashMap<>();

        /**
         * The Gradle build files whose {@code micrometer.version} extra property gets the newer version.
         */
        final Set<Path> micrometerVersionExtraRaises = new LinkedHashSet<>();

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
            for (Path unread : repository.unreadSources) {
                block("`" + unread + "` wasn't read, so the migration can't tell whether it uses the registry");
            }
            for (Path source : repository.sourcesBuildingRegistryOutsideBean) {
                if (repository.bootConfiguresOtlp(source)) {
                    block("`" + source + "` builds the registry outside a `@Bean` method that returns it, so Spring " +
                          "Boot 3 would set up an OTLP registry of its own next to it");
                }
            }
            for (String type : repository.configurationTypes) {
                if (!repository.declaredTypes.contains(type)) {
                    block("`" + type + "`, which implements `NewRelicRegistryConfig`, is outside the repository");
                }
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
                    String lagging = module.laggingMicrometerArtifact(target != null);
                    if (lagging != null) {
                        block("`" + module.path + "` resolves " + lagging + ", which would stay behind Micrometer " +
                              MICROMETER_VERSION);
                        continue;
                    }
                    if (target != null) {
                        Map<String, String> properties = pomProperties.computeIfAbsent(target.path, p -> new TreeMap<>());
                        properties.put(MICROMETER_VERSION_PROPERTY, MICROMETER_VERSION);
                        if (module.declaresMicrometerCoreVersion && !module.micrometerCoreVersionFollowsProperty) {
                            raise(module.path, MICROMETER_CORE);
                        }
                        raise(module.path, olderPinnedArtifacts(module.pinnedMicrometerArtifacts, module.micrometerArtifacts));
                        if (module.prometheusClientVersion != null &&
                            isOlder(module.prometheusClientVersion, PROMETHEUS_CLIENT_VERSION)) {
                            if (module.prometheusClientProperty == null) {
                                block(olderPrometheusClient(module.path, module.prometheusClientVersion));
                                continue;
                            }
                            properties.put(module.prometheusClientProperty, PROMETHEUS_CLIENT_VERSION);
                        }
                        // Spring Boot 2.2 and later import micrometer-bom in the version of that property, and every
                        // micrometer-bom since 1.9 manages the OTLP registry
                        otlpVersion = module.importsMicrometerBom ? null : MICROMETER_VERSION;
                    } else if (module.declaresMicrometerCoreVersion) {
                        raise(module.path, MICROMETER_CORE);
                        raise(module.path, olderPinnedArtifacts(module.pinnedMicrometerArtifacts, module.micrometerArtifacts));
                        otlpVersion = MICROMETER_VERSION;
                    } else if (!module.micrometerCoreManaged && !module.otherDependenciesBringMicrometerCore) {
                        // The OTLP registry brings Micrometer in its own version, nearer than any other dependency
                        raise(module.path, olderPinnedArtifacts(module.pinnedMicrometerArtifacts, module.micrometerArtifacts));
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

        private void raise(Path build, String artifactId) {
            micrometerRaises.computeIfAbsent(build, b -> new TreeSet<>()).add(artifactId);
        }

        private void raise(Path build, Set<String> artifactIds) {
            for (String artifactId : artifactIds) {
                raise(build, artifactId);
            }
        }

        private static String olderPrometheusClient(Path build, String version) {
            return "`" + build + "` resolves the Prometheus client " + version + ", older than the " +
                   PROMETHEUS_CLIENT_VERSION + " that Micrometer " + MICROMETER_VERSION + "'s Prometheus registry needs, " +
                   "and has no property of Spring Boot's to raise it with";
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

            GradleBuild pinning = null;
            for (GradleBuild build : builds) {
                if (build.pinsVersions && pinning == null) {
                    pinning = build;
                }
            }

            // Every project that gets the registry, by declaring it or from another project, moves to a Micrometer
            // the OTLP registry works with
            for (GradleBuild build : builds) {
                if (!build.resolvesNewRelic || build.micrometerVersion == null ||
                    !needsNewerMicrometer(build.micrometerVersion)) {
                    continue;
                }
                if (pinning != null) {
                    block("`" + pinning.path + "` pins versions with `enforcedPlatform`, `strictly` or `force`, " +
                          "which can keep Micrometer at " + build.micrometerVersion);
                    continue;
                }
                boolean throughProperty = !build.declaresMicrometerCoreVersion && build.appliesDependencyManagement;
                String lagging = build.laggingMicrometerArtifact(throughProperty);
                if (lagging != null) {
                    block("`" + build.path + "` resolves " + lagging + ", which would stay behind Micrometer " +
                          MICROMETER_VERSION);
                    continue;
                }
                raise(build.path, olderPinnedArtifacts(build.pinnedMicrometerArtifacts, build.micrometerArtifacts));
                if (build.declaresMicrometerCoreVersion) {
                    raise(build.path, MICROMETER_CORE);
                } else if (throughProperty) {
                    Map<String, String> properties = gradleProperties.computeIfAbsent(
                            rootDirectory(build.path, repository.settingsDirectories), d -> new TreeMap<>());
                    // An extra property in the build file, or in one of a project above it, wins over gradle.properties
                    boolean extra = false;
                    for (GradleBuild setting : builds) {
                        if (setting.reaches(build.project) && setting.setsMicrometerVersionExtra) {
                            extra = true;
                            if (setting.setsMicrometerVersionExtraToExpression) {
                                block("`" + setting.path + "` sets `" + MICROMETER_VERSION_PROPERTY +
                                      "` to something the migration can't change");
                            }
                            micrometerVersionExtraRaises.add(setting.path);
                        }
                    }
                    if (!extra) {
                        properties.put(MICROMETER_VERSION_PROPERTY, MICROMETER_VERSION);
                    }
                    if (build.prometheusClientVersion != null &&
                        isOlder(build.prometheusClientVersion, PROMETHEUS_CLIENT_VERSION)) {
                        String property = build.prometheusClientProperty();
                        if (property == null) {
                            block(olderPrometheusClient(build.path, build.prometheusClientVersion));
                            continue;
                        }
                        properties.put(property, PROMETHEUS_CLIENT_VERSION);
                    }
                    if (properties.isEmpty()) {
                        gradleProperties.remove(rootDirectory(build.path, repository.settingsDirectories));
                    }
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
