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
import org.openrewrite.SourceFile;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.*;

import java.util.*;
import java.util.function.Predicate;

import static org.openrewrite.micrometer.newrelic.NewRelicTypes.*;

/**
 * A {@code NewRelicRegistry.builder(config)...build()} chain, or {@code new NewRelicRegistryBuilder(config)...build()},
 * read from its {@code build()} call.
 */
final class RegistryBuilderChain {

    final J.MethodInvocation build;

    /**
     * The configuration passed to the builder, or {@code null} when the chain can't be migrated.
     */
    final @Nullable Expression config;

    /**
     * Each common attribute as a key and a value, in the order {@code put} added them.
     */
    final List<Expression[]> commonAttributes;

    /**
     * Why the chain can't be migrated, or {@code null} when it can.
     */
    final @Nullable String unsupportedReason;

    private RegistryBuilderChain(J.MethodInvocation build, @Nullable Expression config,
                                 List<Expression[]> commonAttributes, @Nullable String unsupportedReason) {
        this.build = build;
        this.config = config;
        this.commonAttributes = commonAttributes;
        this.unsupportedReason = unsupportedReason;
    }

    boolean isSupported() {
        return unsupportedReason == null;
    }

    /**
     * Read the chain ending in {@code build}, or return {@code null} when it isn't the {@code build()} of New Relic's
     * registry builder.
     */
    static @Nullable RegistryBuilderChain of(J.MethodInvocation build) {
        if (!"build".equals(build.getSimpleName()) || build.getMethodType() == null ||
            !isRegistryBuilder(build.getMethodType().getDeclaringType())) {
            return null;
        }
        Expression attributes = null;
        Expression select = unwrap(build.getSelect());
        while (select instanceof J.MethodInvocation &&
               ((J.MethodInvocation) select).getMethodType() != null &&
               isRegistryBuilder(((J.MethodInvocation) select).getMethodType().getDeclaringType()) &&
               !"builder".equals(((J.MethodInvocation) select).getSimpleName())) {
            J.MethodInvocation call = (J.MethodInvocation) select;
            if ("commonAttributes".equals(call.getSimpleName())) {
                if (attributes != null) {
                    return unsupported(build, "`commonAttributes(..)` is called more than once");
                }
                attributes = call.getArguments().get(0);
            } else {
                return unsupported(build, "`" + call.getSimpleName() + "(..)` has no counterpart on Micrometer's OTLP registry");
            }
            select = unwrap(call.getSelect());
        }

        Expression config;
        if (select instanceof J.MethodInvocation && "builder".equals(((J.MethodInvocation) select).getSimpleName()) &&
            ((J.MethodInvocation) select).getMethodType() != null &&
            isRegistry(((J.MethodInvocation) select).getMethodType().getDeclaringType())) {
            config = ((J.MethodInvocation) select).getArguments().get(0);
        } else if (select instanceof J.NewClass && ((J.NewClass) select).getBody() == null &&
                   isRegistryBuilder(((J.NewClass) select).getType())) {
            config = ((J.NewClass) select).getArguments().get(0);
        } else {
            return unsupported(build, "the registry builder is created somewhere else than in this chain");
        }

        List<Expression[]> pairs = new ArrayList<>();
        if (attributes != null) {
            Expression e = unwrap(attributes);
            while (e instanceof J.MethodInvocation && "put".equals(((J.MethodInvocation) e).getSimpleName()) &&
                   ((J.MethodInvocation) e).getMethodType() != null &&
                   TypeUtils.isOfClassType(((J.MethodInvocation) e).getMethodType().getDeclaringType(), ATTRIBUTES) &&
                   ((J.MethodInvocation) e).getArguments().size() == 2) {
                J.MethodInvocation put = (J.MethodInvocation) e;
                pairs.add(0, new Expression[]{put.getArguments().get(0), put.getArguments().get(1)});
                e = unwrap(put.getSelect());
            }
            if (!(e instanceof J.NewClass) || ((J.NewClass) e).getBody() != null ||
                !TypeUtils.isOfClassType(((J.NewClass) e).getType(), ATTRIBUTES) ||
                !isNoArguments((J.NewClass) e)) {
                return unsupported(build, "the common attributes aren't an inline `new Attributes().put(..)` chain");
            }
        }
        return new RegistryBuilderChain(build, config, pairs, null);
    }

    /**
     * Where the chain has common attributes, the statement that assigns the registry to a variable, after which they
     * are added as common tags. {@code null} when the chain has no common attributes, or isn't assigned that way.
     *
     * @param cursor the cursor of the {@code build()} call
     */
    static @Nullable Statement assigningStatement(Cursor cursor) {
        Cursor parent = cursor.getParentTreeCursor();
        while (parent.getValue() instanceof J.Parentheses) {
            parent = parent.getParentTreeCursor();
        }
        Object value = parent.getValue();
        if (value instanceof J.VariableDeclarations.NamedVariable) {
            Cursor declarations = parent.getParentTreeCursor();
            if (declarations.getValue() instanceof J.VariableDeclarations &&
                ((J.VariableDeclarations) declarations.getValue()).getVariables().size() == 1 &&
                isStatementOfCode(declarations)) {
                return declarations.getValue();
            }
        } else if (value instanceof J.Assignment && isStatementOfCode(parent)) {
            return (J.Assignment) value;
        }
        return null;
    }

    /**
     * Whether a statement is in a block of code, after which another statement can go, rather than a field
     * declaration in the body of a class.
     */
    private static boolean isStatementOfCode(Cursor statement) {
        Cursor block = statement.getParentTreeCursor();
        if (!(block.getValue() instanceof J.Block)) {
            return false;
        }
        Object owner = block.getParentTreeCursor().getValue();
        return !(owner instanceof J.ClassDeclaration) && !(owner instanceof J.NewClass);
    }

    private static boolean isNoArguments(J.NewClass newClass) {
        return newClass.getArguments().isEmpty() ||
               newClass.getArguments().size() == 1 && newClass.getArguments().get(0) instanceof J.Empty;
    }

    private static RegistryBuilderChain unsupported(J.MethodInvocation build, String reason) {
        return new RegistryBuilderChain(build, null, Collections.emptyList(), reason);
    }

    /**
     * Types a {@code @Bean} method may declare for the registry it returns, which the migration narrows to
     * {@code OtlpMeterRegistry} so that Spring Boot 3 sees a bean of that type and sets up no OTLP registry of its own.
     */
    static final Set<String> NARROWABLE_REGISTRY_TYPES = new HashSet<>(Arrays.asList(
            "io.micrometer.core.instrument.MeterRegistry", "io.micrometer.core.instrument.push.PushMeterRegistry"));

    /**
     * Whether the chain at a cursor builds what a {@code @Bean} method returns.
     */
    static boolean isReturnedFromBean(Cursor cursor) {
        for (Cursor c = cursor.getParentTreeCursor(); !c.isRoot(); c = c.getParentTreeCursor()) {
            Object value = c.getValue();
            if (value instanceof J.MethodDeclaration) {
                J.MethodDeclaration method = (J.MethodDeclaration) value;
                return isBean(method) && returnsOnly(method, NewRelicTypes::isRegistry);
            }
            if (value instanceof J.Lambda || value instanceof J.ClassDeclaration || value instanceof J.NewClass ||
                value instanceof SourceFile) {
                return false;
            }
        }
        return false;
    }

    static boolean isBean(J.MethodDeclaration method) {
        for (J.Annotation annotation : method.getLeadingAnnotations()) {
            if (TypeUtils.isOfClassType(annotation.getType(), "org.springframework.context.annotation.Bean")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a method declares the registry's type, or one {@link #NARROWABLE_REGISTRY_TYPES} names, and each of its
     * return statements returns a registry.
     */
    static boolean returnsOnly(J.MethodDeclaration method, Predicate<@Nullable JavaType> isRegistry) {
        TypeTree returnType = method.getReturnTypeExpression();
        if (returnType == null || method.getBody() == null) {
            return false;
        }
        JavaType.FullyQualified type = TypeUtils.asFullyQualified(returnType.getType());
        if (!isRegistry.test(returnType.getType()) &&
            (type == null || !NARROWABLE_REGISTRY_TYPES.contains(type.getFullyQualifiedName()))) {
            return false;
        }
        List<J.Return> returns = returns(method);
        for (J.Return aReturn : returns) {
            if (aReturn.getExpression() == null || !isRegistry.test(aReturn.getExpression().getType())) {
                return false;
            }
        }
        return !returns.isEmpty();
    }

    /**
     * The return statements of a method's own body, without those of the lambdas and classes in it.
     */
    static List<J.Return> returns(J.MethodDeclaration method) {
        List<J.Return> returns = new ArrayList<>();
        new JavaIsoVisitor<List<J.Return>>() {
            @Override
            public J.Return visitReturn(J.Return aReturn, List<J.Return> r) {
                r.add(aReturn);
                return aReturn;
            }

            @Override
            public J.Lambda visitLambda(J.Lambda lambda, List<J.Return> r) {
                return lambda;
            }

            @Override
            public J.NewClass visitNewClass(J.NewClass newClass, List<J.Return> r) {
                return newClass;
            }

            @Override
            public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, List<J.Return> r) {
                return classDecl;
            }
        }.visit(method.getBody(), returns);
        return returns;
    }

    static @Nullable Expression unwrap(@Nullable Expression e) {
        while (e instanceof J.Parentheses) {
            Object tree = ((J.Parentheses<?>) e).getTree();
            if (!(tree instanceof Expression)) {
                break;
            }
            e = (Expression) tree;
        }
        return e;
    }
}
