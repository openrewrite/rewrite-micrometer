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

    /**
     * Whether a source file refers to New Relic's registry or the Telemetry SDK under it.
     */
    static boolean usesNewRelic(JavaSourceFile sourceFile) {
        for (JavaType type : sourceFile.getTypesInUse().getTypesInUse()) {
            if (type instanceof JavaType.FullyQualified &&
                isNewRelicTypeName(((JavaType.FullyQualified) type).getFullyQualifiedName())) {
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
     * The calls and instantiations of the builder chains that can be migrated, which are the only places the builder
     * and {@code Attributes} may be used.
     */
    private final Set<UUID> migratableChainMembers = new HashSet<>();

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
        JavaType.FullyQualified declaringType = type.getDeclaringType();
        if (isRegistryBuilder(declaringType) || TypeUtils.isOfClassType(declaringType, ATTRIBUTES) ||
            isRegistry(declaringType) && "builder".equals(method.getSimpleName())) {
            if (!migratableChainMembers.contains(method.getId())) {
                RegistryBuilderChain chain = RegistryBuilderChain.of(method);
                if (chain != null && chain.unsupportedReason != null) {
                    return mark(m, chain.unsupportedReason);
                } else if (chain != null) {
                    return mark(m, "the common attributes are only migrated where the registry is assigned to a variable");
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
        if ((isRegistryBuilder(newClass.getType()) || TypeUtils.isOfClassType(newClass.getType(), ATTRIBUTES)) &&
            !migratableChainMembers.contains(newClass.getId()) && !isInSelectOfBuild()) {
            return mark(n, "`" + ((JavaType.FullyQualified) newClass.getType()).getClassName() +
                                         "` is used outside a registry `builder(..)...build()` chain");
        }
        if (newClass.getBody() != null && newClass.getClazz() != null &&
            isRegistryConfig(newClass.getClazz().getType())) {
            String reason = unsupportedConfiguration(newClass.getBody());
            if (reason != null) {
                return mark(n, reason);
            }
        }
        return n;
    }

    @Override
    public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, ExecutionContext ctx) {
        J.ClassDeclaration c = super.visitClassDeclaration(classDecl, ctx);
        if (implementsRegistryConfigDirectly(classDecl)) {
            if (classDecl.getKind() == J.ClassDeclaration.Kind.Type.Interface) {
                return mark(c, "an interface that extends `NewRelicRegistryConfig`");
            }
            String reason = unsupportedConfiguration(classDecl.getBody());
            if (reason != null) {
                return mark(c, reason);
            }
        } else if (isAssignableToRegistryConfig(classDecl.getType())) {
            for (Statement statement : classDecl.getBody().getStatements()) {
                if (statement instanceof J.MethodDeclaration &&
                    CONFIG_ONLY_METHODS.contains(((J.MethodDeclaration) statement).getSimpleName())) {
                    return mark(c, "extends an implementation of `NewRelicRegistryConfig` " +
                                                 "and overrides `" + ((J.MethodDeclaration) statement).getSimpleName() + "()`");
                }
            }
        }
        return c;
    }

    @Override
    public J.MemberReference visitMemberReference(J.MemberReference memberRef, ExecutionContext ctx) {
        J.MemberReference m = super.visitMemberReference(memberRef, ctx);
        JavaType.Method type = memberRef.getMethodType();
        if (type != null && (isRegistryBuilder(type.getDeclaringType()) ||
                             isRegistry(type.getDeclaringType()) && "builder".equals(type.getName()) ||
                             isRegistryConfig(type.getDeclaringType()) && CONFIG_ONLY_METHODS.contains(type.getName()))) {
            return mark(m, "a method reference to `" + type.getName() + "`");
        }
        return m;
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
     * Why the body of a {@code NewRelicRegistryConfig} implementation can't be migrated, or {@code null} when it can.
     */
    private static @Nullable String unsupportedConfiguration(J.Block body) {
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
