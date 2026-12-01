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
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Tree;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.SearchResult;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.openrewrite.micrometer.newrelic.NewRelicTypes.*;

/**
 * Marks each use of New Relic's Micrometer registry that {@link MigrateNewRelicRegistryCode} can't migrate faithfully.
 * A repository with any such mark is left as it is, so that it doesn't end up half on one registry and half on the
 * other. A source file returned unchanged has nothing that stops the migration.
 */
class UnsupportedNewRelicUsage extends JavaIsoVisitor<ExecutionContext> {

    private static final String PREFIX = "Not migrated to the OTLP registry: ";

    private static final String STEP_METER_REGISTRY = "io.micrometer.core.instrument.step.StepMeterRegistry";
    private static final String USED_AS_STEP_METER_REGISTRY = "the registry is used as a `StepMeterRegistry`, which `OtlpMeterRegistry` isn't";
    private static final String STEP_REGISTRY_CONFIG = "io.micrometer.core.instrument.step.StepRegistryConfig";
    private static final String USED_AS_STEP_REGISTRY_CONFIG = "the configuration is used as a `StepRegistryConfig`, which `OtlpConfig` isn't";

    /**
     * Methods a configuration that extends another class must not inherit from it, since the migration reads or
     * writes them in the configuration's own body.
     */
    private static final Set<String> MIGRATED_CONFIG_METHODS = new HashSet<>();

    static {
        MIGRATED_CONFIG_METHODS.addAll(CONFIG_ONLY_METHODS);
        MIGRATED_CONFIG_METHODS.addAll(GENERATED_METHODS);
        MIGRATED_CONFIG_METHODS.add("prefix");
    }

    /**
     * Whether a source file refers to New Relic's registry or the Telemetry SDK under it, or to a class that
     * implements the registry's configuration.
     */
    static boolean usesNewRelic(JavaSourceFile sourceFile) {
        for (JavaType type : sourceFile.getTypesInUse().getTypesInUse()) {
            if (type instanceof JavaType.FullyQualified &&
                (isNewRelicTypeName(((JavaType.FullyQualified) type).getFullyQualifiedName()) ||
                 isAssignableToRegistryConfig(type))) {
                return true;
            }
        }
        for (J.Import anImport : sourceFile.getImports()) {
            if (isNewRelicTypeName(anImport.getTypeName())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Marks the imports of the registry in a source file, or the whole file where it imports none, with why the
     * builds of its repository can't be migrated.
     */
    static JavaSourceFile markBuildBlocker(JavaSourceFile sourceFile, String reason) {
        Set<UUID> marked = new HashSet<>();
        JavaSourceFile s = (JavaSourceFile) new JavaIsoVisitor<Set<UUID>>() {
            @Override
            public J.Import visitImport(J.Import anImport, Set<UUID> marked) {
                if (isNewRelicTypeName(anImport.getTypeName())) {
                    marked.add(anImport.getId());
                    return SearchResult.found(anImport, PREFIX + reason);
                }
                return anImport;
            }

            @Override
            public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, Set<UUID> marked) {
                return classDecl;
            }
        }.visitNonNull(sourceFile, marked);
        return marked.isEmpty() ? SearchResult.found(s, PREFIX + reason) : s;
    }

    /**
     * The calls and instantiations of the builder chains that can be migrated, which are the only places the builder
     * and {@code Attributes} may be used.
     */
    private final Set<UUID> migratableChainMembers = new HashSet<>();

    /**
     * Whether a registry is built anywhere but in a {@code @Bean} method that returns it, where Spring Boot 3 doesn't
     * see it as the OTLP registry it would otherwise set up itself.
     */
    boolean registryOutsideBean;

    /**
     * Whether this visitor found anything that stops the migration, which a source file it already marked in an
     * earlier cycle doesn't show by changing.
     */
    boolean found;

    private <T extends Tree> T mark(T tree, String reason) {
        found = true;
        return SearchResult.found(tree, PREFIX + reason);
    }

    @Override
    public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
        if (tree instanceof JavaSourceFile && !(tree instanceof J.CompilationUnit)) {
            // Kotlin and Groovy sources: mark the imports of the registry, and leave the rest alone
            return new JavaIsoVisitor<ExecutionContext>() {
                @Override
                public J.Import visitImport(J.Import anImport, ExecutionContext ctx) {
                    if (isNewRelicTypeName(anImport.getTypeName())) {
                        return mark(anImport, "the migration rewrites Java sources only");
                    }
                    return anImport;
                }
            }.visit(tree, ctx);
        }
        return super.visit(tree, ctx);
    }

    @Override
    public J.CompilationUnit visitCompilationUnit(J.CompilationUnit cu, ExecutionContext ctx) {
        new JavaIsoVisitor<Set<UUID>>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Set<UUID> members) {
                RegistryBuilderChain chain = RegistryBuilderChain.of(method);
                if (chain != null && chain.isSupported() && !RegistryBuilderChain.isReturnedFromBean(getCursor())) {
                    registryOutsideBean = true;
                }
                if (chain != null && chain.isSupported() &&
                    (chain.commonAttributes.isEmpty() || RegistryBuilderChain.assigningStatement(getCursor()) != null)) {
                    new JavaIsoVisitor<Set<UUID>>() {
                        @Override
                        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation m, Set<UUID> ids) {
                            ids.add(m.getId());
                            return m.equals(method) || isPartOfChain(m) ? super.visitMethodInvocation(m, ids) : m;
                        }

                        @Override
                        public J.NewClass visitNewClass(J.NewClass newClass, Set<UUID> ids) {
                            if (isRegistryBuilder(newClass.getType()) ||
                                TypeUtils.isOfClassType(newClass.getType(), ATTRIBUTES)) {
                                ids.add(newClass.getId());
                            }
                            return newClass;
                        }

                        private boolean isPartOfChain(J.MethodInvocation m) {
                            JavaType.Method type = m.getMethodType();
                            return type != null && (isRegistryBuilder(type.getDeclaringType()) ||
                                                    isRegistry(type.getDeclaringType()) ||
                                                    TypeUtils.isOfClassType(type.getDeclaringType(), ATTRIBUTES));
                        }
                    }.visit(method.getSelect(), members, getCursor());
                    members.add(method.getId());
                }
                return super.visitMethodInvocation(method, members);
            }
        }.visit(cu, migratableChainMembers);

        J.CompilationUnit c = super.visitCompilationUnit(cu, ctx);
        for (JavaType type : cu.getTypesInUse().getTypesInUse()) {
            if (type instanceof JavaType.FullyQualified) {
                String fqn = ((JavaType.FullyQualified) type).getFullyQualifiedName();
                if (isNewRelicTypeName(fqn) && !isMigratedType(fqn)) {
                    return mark(c, "uses `" + fqn + "` of the New Relic Telemetry SDK");
                }
            }
        }
        return c;
    }

    private static boolean isMigratedType(String fqn) {
        return fqn.equals(REGISTRY) || fqn.equals(REGISTRY_CONFIG) ||
               fqn.equals(LEGACY_REGISTRY) || fqn.equals(LEGACY_REGISTRY_CONFIG) ||
               fqn.equals(REGISTRY + "$NewRelicRegistryBuilder") ||
               fqn.equals(LEGACY_REGISTRY + "$NewRelicRegistryBuilder") ||
               fqn.equals(ATTRIBUTES);
    }

    @Override
    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
        J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
        JavaType.Method type = method.getMethodType();
        if (type == null) {
            return m;
        }
        String stepUse = stepTypeUse(type, method.getArguments());
        if (stepUse != null) {
            return mark(m, stepUse);
        }
        JavaType.FullyQualified declaringType = type.getDeclaringType();
        if (isRegistryBuilder(declaringType) || TypeUtils.isOfClassType(declaringType, ATTRIBUTES) ||
            isRegistry(declaringType) && "builder".equals(method.getSimpleName())) {
            if (!migratableChainMembers.contains(method.getId())) {
                RegistryBuilderChain chain = RegistryBuilderChain.of(method);
                if (chain != null && chain.unsupportedReason != null) {
                    return mark(m, chain.unsupportedReason);
                } else if (chain != null) {
                    return mark(m, "the common attributes are only migrated where a statement in a block of code assigns the registry to a variable");
                } else if (!isInSelectOfBuild()) {
                    return mark(m, "the registry builder is used outside a `builder(..)...build()` chain");
                }
            }
        } else if (isRegistryConfig(declaringType) && CONFIG_ONLY_METHODS.contains(method.getSimpleName())) {
            return mark(m, "`OtlpConfig` has no `" + method.getSimpleName() + "()`");
        }
        return m;
    }

    /**
     * Why passing these arguments uses the registry or its configuration as a step type the OTLP ones aren't, or
     * {@code null} when they don't.
     */
    private static @Nullable String stepTypeUse(JavaType.@Nullable Method type, List<Expression> arguments) {
        if (type == null) {
            return null;
        }
        List<JavaType> parameters = type.getParameterTypes();
        for (int i = 0; i < arguments.size() && i < parameters.size(); i++) {
            if (TypeUtils.isOfClassType(parameters.get(i), STEP_METER_REGISTRY) && isRegistry(arguments.get(i).getType())) {
                return USED_AS_STEP_METER_REGISTRY;
            }
            if (TypeUtils.isOfClassType(parameters.get(i), STEP_REGISTRY_CONFIG) &&
                isAssignableToRegistryConfig(arguments.get(i).getType())) {
                return USED_AS_STEP_REGISTRY_CONFIG;
            }
        }
        return null;
    }

    /**
     * Why a variable, return value or cast of this type keeps the registry or its configuration as a step type the
     * OTLP ones aren't, or {@code null} when it doesn't.
     */
    private static @Nullable String stepType(@Nullable JavaType type) {
        if (TypeUtils.isOfClassType(type, STEP_METER_REGISTRY)) {
            return USED_AS_STEP_METER_REGISTRY;
        } else if (TypeUtils.isOfClassType(type, STEP_REGISTRY_CONFIG)) {
            return USED_AS_STEP_REGISTRY_CONFIG;
        }
        return null;
    }

    @Override
    public J.VariableDeclarations visitVariableDeclarations(J.VariableDeclarations multiVariable, ExecutionContext ctx) {
        J.VariableDeclarations v = super.visitVariableDeclarations(multiVariable, ctx);
        Object parent = getCursor().getParentTreeCursor().getValue();
        // What a method or lambda is called with is checked where it is called
        String stepType = parent instanceof J.MethodDeclaration || parent instanceof J.Lambda.Parameters ? null :
                stepType(multiVariable.getType());
        if (stepType != null) {
            return mark(v, stepType);
        }
        return v;
    }

    @Override
    public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
        J.MethodDeclaration m = super.visitMethodDeclaration(method, ctx);
        String stepType = method.getReturnTypeExpression() == null ? null : stepType(method.getReturnTypeExpression().getType());
        if (stepType != null) {
            return mark(m, stepType);
        }
        return m;
    }

    @Override
    public J.TypeCast visitTypeCast(J.TypeCast typeCast, ExecutionContext ctx) {
        J.TypeCast t = super.visitTypeCast(typeCast, ctx);
        String stepType = stepType(typeCast.getType());
        if (stepType != null) {
            return mark(t, stepType);
        }
        return t;
    }

    @Override
    public J.Lambda visitLambda(J.Lambda lambda, ExecutionContext ctx) {
        J.Lambda l = super.visitLambda(lambda, ctx);
        if (isAssignableToRegistryConfig(lambda.getType())) {
            return mark(l, "a lambda implements `NewRelicRegistryConfig`");
        }
        return l;
    }

    /**
     * Whether a call or instantiation is part of the expression a builder's {@code build()} call ends, which marks the
     * chain as a whole when it can't be migrated.
     */
    private boolean isInSelectOfBuild() {
        Cursor c = getCursor().getParentTreeCursor();
        while (c.getValue() instanceof Expression || c.getValue() instanceof J.Parentheses) {
            Object value = c.getValue();
            if (value instanceof J.MethodInvocation && RegistryBuilderChain.of((J.MethodInvocation) value) != null) {
                return true;
            }
            c = c.getParentTreeCursor();
        }
        return false;
    }

    @Override
    public J.NewClass visitNewClass(J.NewClass newClass, ExecutionContext ctx) {
        J.NewClass n = super.visitNewClass(newClass, ctx);
        String stepUse = stepTypeUse(newClass.getConstructorType(), newClass.getArguments());
        if (stepUse != null) {
            return mark(n, stepUse);
        }
        if (isRegistry(newClass.getType())) {
            return mark(n, "the registry is constructed without its builder");
        }
        if ((isRegistryBuilder(newClass.getType()) || TypeUtils.isOfClassType(newClass.getType(), ATTRIBUTES)) &&
            !migratableChainMembers.contains(newClass.getId()) && !isInSelectOfBuild()) {
            return mark(n, "`" + ((JavaType.FullyQualified) newClass.getType()).getClassName() +
                                         "` is used outside a registry `builder(..)...build()` chain");
        }
        if (newClass.getBody() != null && newClass.getClazz() != null) {
            JavaType clazz = newClass.getClazz().getType();
            String reason = isRegistryConfig(clazz) ? unsupportedConfiguration(newClass.getBody(), null) :
                    isAssignableToRegistryConfig(clazz) ? overriddenConfigOnlyMethod(newClass.getBody()) : null;
            if (reason != null) {
                return mark(n, reason);
            }
        }
        return n;
    }

    @Override
    public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, ExecutionContext ctx) {
        J.ClassDeclaration c = super.visitClassDeclaration(classDecl, ctx);
        if (classDecl.getExtends() != null && isRegistry(classDecl.getExtends().getType())) {
            return mark(c, "extends the registry");
        }
        if (implementsRegistryConfigDirectly(classDecl)) {
            if (classDecl.getKind() == J.ClassDeclaration.Kind.Type.Interface) {
                return mark(c, "an interface that extends `NewRelicRegistryConfig`");
            }
            if (classDecl.getExtends() != null) {
                String reason = inheritedConfigMethod(classDecl.getExtends());
                if (reason != null) {
                    return mark(c, reason);
                }
            }
            String reason = unsupportedConfiguration(classDecl.getBody(), classDecl.getPrimaryConstructor());
            if (reason != null) {
                return mark(c, reason);
            }
        } else if (isAssignableToRegistryConfig(classDecl.getType())) {
            String reason = overriddenConfigOnlyMethod(classDecl.getBody());
            if (reason != null) {
                return mark(c, reason);
            }
        }
        return c;
    }

    /**
     * Why a subclass of a configuration can't be migrated along with the configuration, for overriding a method
     * {@code OtlpConfig} doesn't have, or {@code null} when it overrides none.
     */
    private static @Nullable String overriddenConfigOnlyMethod(J.Block body) {
        for (Statement statement : body.getStatements()) {
            if (statement instanceof J.MethodDeclaration &&
                CONFIG_ONLY_METHODS.contains(((J.MethodDeclaration) statement).getSimpleName())) {
                return "extends an implementation of `NewRelicRegistryConfig` and overrides `" +
                       ((J.MethodDeclaration) statement).getSimpleName() + "()`";
            }
        }
        return null;
    }

    @Override
    public J.MemberReference visitMemberReference(J.MemberReference memberRef, ExecutionContext ctx) {
        J.MemberReference m = super.visitMemberReference(memberRef, ctx);
        if (isAssignableToRegistryConfig(memberRef.getType())) {
            return mark(m, "a method reference implements `NewRelicRegistryConfig`");
        }
        JavaType.Method type = memberRef.getMethodType();
        if (type != null && (isRegistryBuilder(type.getDeclaringType()) ||
                             isRegistry(type.getDeclaringType()) && "builder".equals(type.getName()) ||
                             isRegistryConfig(type.getDeclaringType()) && CONFIG_ONLY_METHODS.contains(type.getName()))) {
            return mark(m, "a method reference to `" + type.getName() + "`");
        }
        return m;
    }

    /**
     * Why a configuration can't be migrated for what it inherits from the class it extends, or {@code null} when
     * that class declares none of the methods the migration reads or writes.
     */
    private static @Nullable String inheritedConfigMethod(TypeTree superclass) {
        JavaType.FullyQualified type = TypeUtils.asFullyQualified(superclass.getType());
        if (type == null || type instanceof JavaType.Unknown) {
            return "the configuration extends a class whose type isn't known";
        }
        Set<String> seen = new HashSet<>();
        for (JavaType.FullyQualified t = type; t != null && !"java.lang.Object".equals(t.getFullyQualifiedName()) &&
                                               seen.add(t.getFullyQualifiedName()); t = t.getSupertype()) {
            for (JavaType.Method method : t.getMethods()) {
                if (MIGRATED_CONFIG_METHODS.contains(method.getName()) && method.getParameterTypes().isEmpty()) {
                    return "the configuration inherits `" + method.getName() + "()` from `" + t.getClassName() + "`";
                }
            }
        }
        return null;
    }

    static boolean implementsRegistryConfigDirectly(J.ClassDeclaration classDecl) {
        if (classDecl.getImplements() != null) {
            for (TypeTree anImplements : classDecl.getImplements()) {
                if (isRegistryConfig(anImplements.getType())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Why the body of a {@code NewRelicRegistryConfig} implementation, and the components of a record, can't be
     * migrated, or {@code null} when they can.
     */
    private static @Nullable String unsupportedConfiguration(J.Block body, @Nullable List<Statement> recordComponents) {
        if (recordComponents != null) {
            for (Statement component : recordComponents) {
                if (component instanceof J.VariableDeclarations) {
                    for (J.VariableDeclarations.NamedVariable variable : ((J.VariableDeclarations) component).getVariables()) {
                        if (GENERATED_METHODS.contains(variable.getSimpleName())) {
                            return "the configuration already declares `" + variable.getSimpleName() + "()`";
                        }
                    }
                }
            }
        }
        for (Statement statement : body.getStatements()) {
            if (!(statement instanceof J.MethodDeclaration)) {
                continue;
            }
            J.MethodDeclaration method = (J.MethodDeclaration) statement;
            if (GENERATED_METHODS.contains(method.getSimpleName()) && hasNoParameters(method)) {
                return "the configuration already declares `" + method.getSimpleName() + "()`";
            }
            if ("uri".equals(method.getSimpleName()) && hasNoParameters(method)) {
                J.Literal literal = singleReturnLiteral(method);
                if (literal != null && literal.getValue() instanceof String &&
                    otlpEndpointFor((String) literal.getValue()) == null) {
                    return "`uri()` returns `" + literal.getValue() + "`, which isn't one of New Relic's Metric API endpoints";
                }
            }
        }
        return null;
    }

    static boolean hasNoParameters(J.MethodDeclaration method) {
        return method.getParameters().isEmpty() ||
               method.getParameters().size() == 1 && method.getParameters().get(0) instanceof J.Empty;
    }

    /**
     * The literal a method returns, when its body is nothing but {@code return <literal>;}.
     */
    static J.@Nullable Literal singleReturnLiteral(J.MethodDeclaration method) {
        if (method.getBody() == null) {
            return null;
        }
        J.Literal literal = null;
        for (Statement statement : method.getBody().getStatements()) {
            if (statement instanceof J.Empty) {
                continue;
            }
            if (literal != null || !(statement instanceof J.Return)) {
                return null;
            }
            Expression expression = RegistryBuilderChain.unwrap(((J.Return) statement).getExpression());
            if (!(expression instanceof J.Literal)) {
                return null;
            }
            literal = (J.Literal) expression;
        }
        return literal;
    }
}
