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
import org.openrewrite.internal.ListUtils;
import org.openrewrite.marker.Markers;
import org.openrewrite.java.*;
import org.openrewrite.java.tree.*;

import java.util.*;

import static org.openrewrite.micrometer.newrelic.NewRelicTypes.*;
import static org.openrewrite.micrometer.newrelic.UnsupportedNewRelicUsage.hasNoParameters;
import static org.openrewrite.micrometer.newrelic.UnsupportedNewRelicUsage.singleReturnLiteral;

/**
 * Rewrites a Java source file from New Relic's Micrometer registry to Micrometer's OTLP registry, sending to New
 * Relic's OTLP endpoint. Only applied to repositories where {@link UnsupportedNewRelicUsage} marks nothing.
 */
class NewRelicRegistryToOtlpVisitor extends JavaIsoVisitor<ExecutionContext> {

    /**
     * The methods of {@link NewRelicRepository#DROPPABLE_CONFIG_METHODS} that something in the repository calls, which
     * a configuration keeps.
     */
    private final Set<String> invokedConfigMethods;

    NewRelicRegistryToOtlpVisitor(Set<String> invokedConfigMethods) {
        this.invokedConfigMethods = invokedConfigMethods;
    }

    private static final String[][] TYPE_CHANGES = {
            {REGISTRY, OTLP_METER_REGISTRY},
            {LEGACY_REGISTRY, OTLP_METER_REGISTRY},
            {REGISTRY_CONFIG, OTLP_CONFIG},
            {LEGACY_REGISTRY_CONFIG, OTLP_CONFIG}
    };

    private static JavaParser.Builder<?, ?> otlpParser(ExecutionContext ctx) {
        return JavaParser.fromJavaVersion().classpathFromResources(ctx,
                "micrometer-registry-otlp-1.11", "micrometer-core-1.11", "micrometer-commons-1.11",
                "micrometer-observation-1.11");
    }

    @Override
    public J.CompilationUnit visitCompilationUnit(J.CompilationUnit cu, ExecutionContext ctx) {
        J.CompilationUnit c = (J.CompilationUnit) new BuilderChainToConstructor().visitNonNull(cu, ctx);
        Set<UUID> configurations = configurations(c);
        for (String[] typeChange : TYPE_CHANGES) {
            c = (J.CompilationUnit) new ChangeType(typeChange[0], typeChange[1], false).getVisitor().visitNonNull(c, ctx);
        }
        c = (J.CompilationUnit) new TypeNameInString().visitNonNull(c, ctx);
        c = (J.CompilationUnit) new BeanReturnType().visitNonNull(c, ctx);
        return (J.CompilationUnit) new ConfigurationToOtlpConfig(configurations, invokedConfigMethods).visitNonNull(c, ctx);
    }

    /**
     * Declares each {@code @Bean} method that returns the registry as returning {@code OtlpMeterRegistry}, where it
     * declared a supertype such as {@code MeterRegistry}. Spring Boot 3 sets up an OTLP registry of its own unless a
     * bean has that type, and it reads the type a {@code @Bean} method declares.
     */
    private static class BeanReturnType extends JavaIsoVisitor<ExecutionContext> {
        @Override
        public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
            J.MethodDeclaration m = super.visitMethodDeclaration(method, ctx);
            TypeTree returnType = m.getReturnTypeExpression();
            if (returnType == null || TypeUtils.isOfClassType(returnType.getType(), OTLP_METER_REGISTRY) ||
                !RegistryBuilderChain.isBean(m) ||
                !RegistryBuilderChain.returnsOnly(m, t -> TypeUtils.isOfClassType(t, OTLP_METER_REGISTRY))) {
                return m;
            }
            Expression returned = RegistryBuilderChain.returns(m).get(0).getExpression();
            JavaType otlp = returned == null ? null : returned.getType();
            JavaType.FullyQualified declared = TypeUtils.asFullyQualified(returnType.getType());
            if (declared != null) {
                maybeRemoveImport(declared.getFullyQualifiedName());
            }
            maybeAddImport(OTLP_METER_REGISTRY);
            J.Identifier otlpType = new J.Identifier(Tree.randomId(), returnType.getPrefix(), Markers.EMPTY,
                    Collections.emptyList(), "OtlpMeterRegistry", otlp, null);
            JavaType.Method type = m.getMethodType() == null ? null : m.getMethodType().withReturnType(otlp);
            return m.withReturnTypeExpression(otlpType).withMethodType(type).withName(m.getName().withType(type));
        }
    }

    /**
     * Renames the registry's types in strings, such as {@code @ConditionalOnClass(name = ...)}, which would otherwise
     * name a class the migration takes off the classpath.
     */
    private static class TypeNameInString extends JavaIsoVisitor<ExecutionContext> {
        @Override
        public J.Literal visitLiteral(J.Literal literal, ExecutionContext ctx) {
            String otlp = literal.getValue() instanceof String ? otlpTypeNamed((String) literal.getValue()) : null;
            if (otlp == null || literal.getValueSource() == null) {
                return literal;
            }
            return literal.withValue(otlp)
                    .withValueSource(literal.getValueSource().replace((String) literal.getValue(), otlp));
        }
    }

    /**
     * The anonymous classes and class declarations that implement {@code NewRelicRegistryConfig} directly.
     */
    private static Set<UUID> configurations(J.CompilationUnit cu) {
        Set<UUID> ids = new HashSet<>();
        new JavaIsoVisitor<Set<UUID>>() {
            @Override
            public J.NewClass visitNewClass(J.NewClass newClass, Set<UUID> ids) {
                if (newClass.getBody() != null && newClass.getClazz() != null &&
                    isRegistryConfig(newClass.getClazz().getType())) {
                    ids.add(newClass.getId());
                }
                return super.visitNewClass(newClass, ids);
            }

            @Override
            public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, Set<UUID> ids) {
                if (UnsupportedNewRelicUsage.implementsRegistryConfigDirectly(classDecl)) {
                    ids.add(classDecl.getId());
                }
                return super.visitClassDeclaration(classDecl, ids);
            }
        }.visit(cu, ids);
        return ids;
    }

    /**
     * Replaces each {@code NewRelicRegistry.builder(config)...build()} with {@code new OtlpMeterRegistry(config,
     * Clock.SYSTEM)}, and adds its common attributes to the registry as common tags right after the statement that
     * assigns it.
     */
    private static class BuilderChainToConstructor extends JavaVisitor<ExecutionContext> {
        private final Map<UUID, RegistryBuilderChain> commonTagsAfter = new HashMap<>();

        @Override
        public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            J j = super.visitMethodInvocation(method, ctx);
            if (!(j instanceof J.MethodInvocation)) {
                return j;
            }
            J.MethodInvocation m = (J.MethodInvocation) j;
            RegistryBuilderChain chain = RegistryBuilderChain.of(method);
            if (chain == null || !chain.isSupported() || chain.config == null) {
                return m;
            }
            if (!chain.commonAttributes.isEmpty()) {
                Statement statement = RegistryBuilderChain.assigningStatement(getCursor());
                if (statement == null) {
                    return m;
                }
                commonTagsAfter.put(statement.getId(), chain);
            }
            maybeRemoveImport(ATTRIBUTES);
            maybeAddImport(OTLP_METER_REGISTRY);
            String clock = clockReference(getCursor().firstEnclosingOrThrow(J.CompilationUnit.class));
            if (clock.equals("Clock")) {
                maybeAddImport(MICROMETER_CLOCK);
            }
            return JavaTemplate.builder("new OtlpMeterRegistry(#{any(" + OTLP_CONFIG + ")}, " + clock + ".SYSTEM)")
                    .imports(OTLP_METER_REGISTRY, OTLP_CONFIG, MICROMETER_CLOCK)
                    .javaParser(otlpParser(ctx))
                    .build()
                    .apply(getCursor(), m.getCoordinates().replace(), chain.config);
        }

        @Override
        public J visitBlock(J.Block block, ExecutionContext ctx) {
            J.Block b = (J.Block) super.visitBlock(block, ctx);
            for (Statement original : block.getStatements()) {
                RegistryBuilderChain chain = commonTagsAfter.remove(original.getId());
                if (chain == null) {
                    continue;
                }
                Statement statement = null;
                for (Statement s : b.getStatements()) {
                    if (s.getId().equals(original.getId())) {
                        statement = s;
                    }
                }
                Expression registry = statement instanceof J.VariableDeclarations ?
                        ((J.VariableDeclarations) statement).getVariables().get(0).getName() :
                        statement instanceof J.Assignment ? ((J.Assignment) statement).getVariable() : null;
                if (statement == null || registry == null) {
                    continue;
                }
                StringJoiner tags = new StringJoiner(", ");
                List<Object> parameters = new ArrayList<>();
                parameters.add(registry.<Expression>withId(Tree.randomId()).withPrefix(Space.EMPTY));
                for (Expression[] attribute : chain.commonAttributes) {
                    tags.add("#{any(java.lang.String)}");
                    parameters.add(attribute[0]);
                    JavaType valueType = attribute[1].getType();
                    if (TypeUtils.isString(valueType)) {
                        tags.add("#{any(java.lang.String)}");
                    } else {
                        tags.add("String.valueOf(#{any(" + typeName(valueType) + ")})");
                    }
                    parameters.add(attribute[1]);
                }
                b = JavaTemplate.builder("#{any(io.micrometer.core.instrument.MeterRegistry)}.config().commonTags(" + tags + ");")
                        .javaParser(otlpParser(ctx))
                        .build()
                        .apply(new Cursor(getCursor().getParentOrThrow(), b), statement.getCoordinates().after(), parameters.toArray());
            }
            return b;
        }

        private static String typeName(@Nullable JavaType type) {
            if (type instanceof JavaType.Primitive) {
                return ((JavaType.Primitive) type).getKeyword();
            } else if (type instanceof JavaType.FullyQualified) {
                return ((JavaType.FullyQualified) type).getFullyQualifiedName();
            }
            return "java.lang.Object";
        }

        /**
         * {@code Clock}, or Micrometer's {@code Clock} fully qualified where the file already uses another type of
         * that name, such as {@code java.time.Clock}.
         */
        private static String clockReference(J.CompilationUnit cu) {
            for (J.Import anImport : cu.getImports()) {
                if (!anImport.isStatic() && "Clock".equals(anImport.getQualid().getSimpleName()) &&
                    !MICROMETER_CLOCK.equals(anImport.getTypeName())) {
                    return MICROMETER_CLOCK;
                }
            }
            for (JavaType type : cu.getTypesInUse().getTypesInUse()) {
                if (type instanceof JavaType.FullyQualified &&
                    "Clock".equals(((JavaType.FullyQualified) type).getClassName()) &&
                    !MICROMETER_CLOCK.equals(((JavaType.FullyQualified) type).getFullyQualifiedName())) {
                    return MICROMETER_CLOCK;
                }
            }
            for (J.ClassDeclaration classDecl : cu.getClasses()) {
                if ("Clock".equals(classDecl.getSimpleName())) {
                    return MICROMETER_CLOCK;
                }
            }
            return "Clock";
        }
    }

    /**
     * Turns each former {@code NewRelicRegistryConfig} implementation, now an {@code OtlpConfig} one, into a
     * configuration of New Relic's OTLP endpoint. The methods {@code OtlpConfig} lacks stay, without
     * {@code @Override}, and the methods it adds call them.
     */
    private static class ConfigurationToOtlpConfig extends JavaIsoVisitor<ExecutionContext> {
        private static final AnnotationMatcher OVERRIDE = new AnnotationMatcher("@java.lang.Override");

        private final Set<UUID> configurations;
        private final Set<String> invokedConfigMethods;

        ConfigurationToOtlpConfig(Set<UUID> configurations, Set<String> invokedConfigMethods) {
            this.configurations = configurations;
            this.invokedConfigMethods = invokedConfigMethods;
        }

        private boolean isConfigurationBody(Cursor blockCursor) {
            Object parent = blockCursor.getParentTreeCursor().getValue();
            return parent instanceof J.NewClass && configurations.contains(((J.NewClass) parent).getId()) ||
                   parent instanceof J.ClassDeclaration && configurations.contains(((J.ClassDeclaration) parent).getId());
        }

        @Override
        public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
            J.MethodDeclaration m = super.visitMethodDeclaration(method, ctx);
            if (CONFIG_ONLY_METHODS.contains(m.getSimpleName()) && hasNoParameters(m) &&
                isConfigurationBody(getCursor().getParentTreeCursor())) {
                m = withoutOverride(m);
            }
            return m;
        }

        /**
         * Removes {@code @Override} and leaves the rest of the declaration where it was. {@link RemoveAnnotationVisitor}
         * would also put blank lines around the method, which splits up a configuration of one-line methods.
         */
        private static J.MethodDeclaration withoutOverride(J.MethodDeclaration m) {
            List<J.Annotation> annotations = m.getLeadingAnnotations();
            J.Annotation override = null;
            for (J.Annotation annotation : annotations) {
                if (OVERRIDE.matches(annotation)) {
                    override = annotation;
                    break;
                }
            }
            if (override == null) {
                return m;
            }
            J.Annotation removed = override;
            m = m.withLeadingAnnotations(ListUtils.map(annotations, a -> a == removed ? null : a));
            if (annotations.get(0) != removed) {
                return m;
            }
            // What followed the annotation takes its place
            Space prefix = removed.getPrefix();
            if (!m.getLeadingAnnotations().isEmpty()) {
                return m.withLeadingAnnotations(ListUtils.mapFirst(m.getLeadingAnnotations(), a -> a.withPrefix(prefix)));
            }
            if (!m.getModifiers().isEmpty()) {
                return m.withModifiers(ListUtils.mapFirst(m.getModifiers(), mod -> mod.withPrefix(prefix)));
            }
            J.TypeParameters typeParameters = m.getPadding().getTypeParameters();
            if (typeParameters != null) {
                return m.getPadding().withTypeParameters(typeParameters.withPrefix(prefix));
            }
            if (m.getReturnTypeExpression() != null) {
                return m.withReturnTypeExpression(m.getReturnTypeExpression().withPrefix(prefix));
            }
            return m.withName(m.getName().withPrefix(prefix));
        }

        @Override
        public J.Block visitBlock(J.Block block, ExecutionContext ctx) {
            J.Block b = super.visitBlock(block, ctx);
            if (!isConfigurationBody(getCursor())) {
                return b;
            }

            Map<String, J.MethodDeclaration> methods = new HashMap<>();
            for (Statement statement : block.getStatements()) {
                if (statement instanceof J.MethodDeclaration) {
                    J.MethodDeclaration method = (J.MethodDeclaration) statement;
                    if (hasNoParameters(method)) {
                        methods.put(method.getSimpleName(), method);
                    } else if ("get".equals(method.getSimpleName()) && method.getParameters().size() == 1) {
                        methods.put("get(String)", method);
                    }
                }
            }
            // The methods without parameters the configuration has, including the accessors of a record's components
            Set<String> declared = new HashSet<>(methods.keySet());
            declared.addAll(recordComponents(getCursor().getParentTreeCursor().getValue()));

            // Audit mode and the kind of key have no counterpart, so a constant answer nothing calls is dropped
            b = b.withStatements(ListUtils.map(b.getStatements(), s -> {
                if (s instanceof J.MethodDeclaration && hasNoParameters((J.MethodDeclaration) s) &&
                    NewRelicRepository.DROPPABLE_CONFIG_METHODS.contains(((J.MethodDeclaration) s).getSimpleName()) &&
                    !invokedConfigMethods.contains(((J.MethodDeclaration) s).getSimpleName()) &&
                    singleReturnLiteral((J.MethodDeclaration) s) != null) {
                    return null;
                }
                return s;
            }));

            // A configuration reads properties unless its get(String) answers null to everything. One that doesn't
            // declare get(String) inherits it, or is abstract and leaves it to its subclasses.
            J.MethodDeclaration get = methods.get("get(String)");
            J.Literal getLiteral = get == null ? null : singleReturnLiteral(get);
            boolean readsProperties = getLiteral == null || getLiteral.getValue() != null;

            StringBuilder code = new StringBuilder();
            if (readsProperties && !declared.contains("prefix")) {
                // Keeps the property names the configuration was read from
                code.append("@Override\npublic String prefix() {\nreturn \"newrelic\";\n}\n\n");
            }

            code.append("@Override\npublic String url() {\n");
            J.MethodDeclaration uri = methods.get("uri");
            J.Literal uriLiteral = uri == null ? null : singleReturnLiteral(uri);
            if (uriLiteral != null && uriLiteral.getValue() instanceof String &&
                otlpEndpointFor((String) uriLiteral.getValue()) != null) {
                code.append("return \"").append(otlpEndpointFor((String) uriLiteral.getValue())).append("\";\n");
            } else if (!declared.contains("uri") && !readsProperties || uriLiteral != null && uriLiteral.getValue() == null) {
                code.append("return \"" + US_OTLP_ENDPOINT + "\";\n");
            } else {
                code.append("String metricApiUri = ").append(declared.contains("uri") ? "uri()" : "get(prefix() + \".uri\")").append(";\n")
                        .append("if (metricApiUri != null && metricApiUri.contains(\"metric-api.eu.\")) {\n")
                        .append("return \"" + EU_OTLP_ENDPOINT + "\";\n}\n")
                        .append("if (metricApiUri != null && metricApiUri.contains(\"gov-metric-api.\")) {\n")
                        .append("return \"" + GOV_OTLP_ENDPOINT + "\";\n}\n")
                        .append("return \"" + US_OTLP_ENDPOINT + "\";\n");
            }
            code.append("}\n\n");

            J.MethodDeclaration useLicenseKey = methods.get("useLicenseKey");
            J.Literal useLicenseKeyLiteral = useLicenseKey == null ? null : singleReturnLiteral(useLicenseKey);
            code.append("@Override\npublic Map<String, String> headers() {\n");
            boolean licenseKey = useLicenseKeyLiteral != null && Boolean.TRUE.equals(useLicenseKeyLiteral.getValue());
            code.append("return Collections.singletonMap(\"api-key\", ")
                    .append(declared.contains("apiKey") ? "apiKey()" : "get(prefix() + \".apiKey\")")
                    .append(");\n}\n\n");

            code.append("@Override\npublic AggregationTemporality aggregationTemporality() {\n")
                    .append("return AggregationTemporality.DELTA;\n}\n\n");

            code.append("@Override\npublic Map<String, String> resourceAttributes() {\n")
                    .append("Map<String, String> attributes = new HashMap<>(OtlpConfig.super.resourceAttributes());\n")
                    .append("attributes.put(\"instrumentation.provider\", \"micrometer\");\n");
            J.MethodDeclaration serviceName = methods.get("serviceName");
            J.Literal serviceNameLiteral = serviceName == null ? null : singleReturnLiteral(serviceName);
            if (serviceNameLiteral != null && serviceNameLiteral.getValue() != null) {
                code.append("attributes.put(\"service.name\", serviceName());\n");
            } else if (declared.contains("serviceName") && serviceNameLiteral == null) {
                code.append("String serviceName = serviceName();\n")
                        .append("if (serviceName != null) {\n")
                        .append("attributes.put(\"service.name\", serviceName);\n}\n");
            }
            code.append("return attributes;\n}\n");

            b = JavaTemplate.builder(code.toString())
                    .contextSensitive()
                    .imports(OTLP_CONFIG, AGGREGATION_TEMPORALITY, "java.util.Collections", "java.util.HashMap", "java.util.Map")
                    .javaParser(otlpParser(ctx))
                    .build()
                    .apply(new Cursor(getCursor().getParentOrThrow(), b), b.getCoordinates().lastStatement());

            b = b.withStatements(ListUtils.map(b.getStatements(), s -> {
                if (!(s instanceof J.MethodDeclaration) || block.getStatements().contains(s)) {
                    return s;
                }
                J.MethodDeclaration m = (J.MethodDeclaration) s;
                if ("url".equals(m.getSimpleName()) && m.getBody() != null && m.getBody().getStatements().size() > 1) {
                    return withComment(m, "New Relic's OTLP endpoint in the region of the configured Metric API URI");
                } else if ("headers".equals(m.getSimpleName()) && !licenseKey) {
                    return withComment(m, "New Relic's OTLP endpoint takes a license key, not an Insert API key");
                }
                return s;
            }));

            JavaType.Method inheritedGet = get == null ? inheritedGet(getCursor().getParentTreeCursor().getValue()) : null;
            if (inheritedGet != null) {
                b = withInheritedGet(b, inheritedGet);
            }

            maybeAddImport(OTLP_CONFIG);
            maybeAddImport(AGGREGATION_TEMPORALITY);
            maybeAddImport("java.util.Collections");
            maybeAddImport("java.util.HashMap");
            maybeAddImport("java.util.Map");
            return b;
        }

        /**
         * The names of a record's components, whose accessors answer the configuration's methods of those names.
         */
        private static Set<String> recordComponents(Object owner) {
            Set<String> names = new HashSet<>();
            if (owner instanceof J.ClassDeclaration && ((J.ClassDeclaration) owner).getPrimaryConstructor() != null) {
                for (Statement component : ((J.ClassDeclaration) owner).getPrimaryConstructor()) {
                    if (component instanceof J.VariableDeclarations) {
                        for (J.VariableDeclarations.NamedVariable variable : ((J.VariableDeclarations) component).getVariables()) {
                            names.add(variable.getSimpleName());
                        }
                    }
                }
            }
            return names;
        }

        /**
         * The {@code get(String)} a configuration class inherits from the class it extends, or {@code null} when it
         * inherits only the abstract one of {@code MeterRegistryConfig}.
         */
        private static JavaType.@Nullable Method inheritedGet(Object owner) {
            if (!(owner instanceof J.ClassDeclaration) || ((J.ClassDeclaration) owner).getType() == null) {
                return null;
            }
            for (JavaType.FullyQualified t = ((J.ClassDeclaration) owner).getType().getSupertype();
                 t != null && !"java.lang.Object".equals(t.getFullyQualifiedName()); t = t.getSupertype()) {
                for (JavaType.Method method : t.getMethods()) {
                    if ("get".equals(method.getName()) && method.getParameterTypes().size() == 1 &&
                        TypeUtils.isString(method.getParameterTypes().get(0))) {
                        return method;
                    }
                }
            }
            return null;
        }

        /**
         * Gives the {@code get(..)} calls of the written methods the type of the inherited {@code get(String)} they
         * call, which the template, not seeing the superclass, attributes to {@code MeterRegistryConfig}.
         */
        private static J.Block withInheritedGet(J.Block block, JavaType.Method inheritedGet) {
            return (J.Block) new JavaIsoVisitor<Integer>() {
                @Override
                public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                    J.MethodInvocation m = super.visitMethodInvocation(method, p);
                    if ("get".equals(m.getSimpleName()) && m.getSelect() == null && m.getMethodType() != null &&
                        TypeUtils.isOfClassType(m.getMethodType().getDeclaringType(), METER_REGISTRY_CONFIG)) {
                        return m.withMethodType(inheritedGet).withName(m.getName().withType(inheritedGet));
                    }
                    return m;
                }
            }.visitNonNull(block, 0);
        }

        /**
         * Puts a line comment above the first statement of a method.
         */
        private static J.MethodDeclaration withComment(J.MethodDeclaration method, String comment) {
            J.Block body = method.getBody();
            if (body == null || body.getStatements().isEmpty()) {
                return method;
            }
            return method.withBody(body.withStatements(ListUtils.mapFirst(body.getStatements(), first -> {
                String indent = first.getPrefix().getIndent();
                String whitespace = first.getPrefix().getWhitespace();
                return first.withPrefix(Space.build(whitespace, Collections.singletonList(
                        new TextComment(false, " " + comment, whitespace.substring(0, whitespace.length() - indent.length()) + indent, Markers.EMPTY))));
            })));
        }
    }
}
