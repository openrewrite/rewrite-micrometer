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
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;

import java.util.Collections;
import java.util.Set;

/**
 * Rewrites the Java code that builds New Relic's Micrometer registry to build Micrometer's OTLP registry instead,
 * configured for New Relic's OTLP endpoint. A repository where any use can't be migrated faithfully is left alone,
 * and each such use is marked.
 */
@Value
@EqualsAndHashCode(callSuper = false)
public class MigrateNewRelicRegistryCode extends ScanningRecipe<MigrateNewRelicRegistryCode.Accumulator> {

    @Getter
    String displayName = "Migrate code from the New Relic Micrometer registry to the OTLP registry";

    @Getter
    String description = "Rewrites `NewRelicRegistryConfig` implementations from `com.newrelic.telemetry:micrometer-registry-new-relic` " +
                         "to `OtlpConfig` implementations that send to New Relic's OTLP endpoint, and " +
                         "`NewRelicRegistry.builder(config).build()` to `new OtlpMeterRegistry(config, Clock.SYSTEM)`. " +
                         "The API key goes in the `api-key` header, the region of a configured Metric API URI picks the OTLP endpoint, " +
                         "metrics use delta temporality as the New Relic registry's did, the service name and " +
                         "`instrumentation.provider=micrometer` become resource attributes, and common attributes become common tags. " +
                         "Methods `OtlpConfig` lacks, such as `apiKey()`, stay without `@Override`, and a `@Bean` method that returns the registry " +
                         "as a `MeterRegistry` returns it as an `OtlpMeterRegistry`, so that Spring Boot 3 sets up no OTLP registry of its own. " +
                         "Both the package of 0.6.0 and later " +
                         "(`com.newrelic.telemetry.micrometer`) and the one before it (`io.micrometer`) are migrated. " +
                         "A repository with a use that can't be migrated faithfully, such as a custom `HttpSender`, Kotlin code, " +
                         "direct use of the Telemetry SDK, or a registry Spring Boot 3 wouldn't see as a bean, is left as it is, " +
                         "with that use marked, and so is one whose Maven " +
                         "or Gradle builds get the registry from somewhere `MigrateNewRelicRegistryDependency` can't change, " +
                         "such as a version catalog or a parent outside the repository. " +
                         "New Relic's OTLP endpoint takes a license key, so a configuration that used an Insert API key needs a license key instead.";

    @Override
    public Set<String> getTags() {
        return Collections.singleton("micrometer");
    }

    public static class Accumulator {
        final NewRelicRepository repository = new NewRelicRepository();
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
                }
                return tree;
            }
        };
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator acc) {
        NewRelicRepository repository = acc.repository;
        if (!repository.usesNewRelic) {
            return TreeVisitor.noop();
        }
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (!(tree instanceof JavaSourceFile) ||
                    !repository.newRelicSources.contains(((JavaSourceFile) tree).getSourcePath())) {
                    return tree;
                }
                if (repository.unsupportedCode) {
                    return new UnsupportedNewRelicUsage().visit(tree, ctx);
                }
                String buildBlocker = repository.buildBlocker();
                if (buildBlocker != null) {
                    return UnsupportedNewRelicUsage.markBuildBlocker((JavaSourceFile) tree, buildBlocker);
                }
                return tree instanceof J.CompilationUnit ?
                        new NewRelicRegistryToOtlpVisitor(repository.invokedConfigMethods).visit(tree, ctx) : tree;
            }
        };
    }
}
