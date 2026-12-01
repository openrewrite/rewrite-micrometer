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
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * The types of New Relic's Micrometer registry, {@code com.newrelic.telemetry:micrometer-registry-new-relic}, in both
 * the package layout it has had since 0.6.0 and the one it had before.
 */
final class NewRelicTypes {

    static final String REGISTRY = "com.newrelic.telemetry.micrometer.NewRelicRegistry";
    static final String REGISTRY_CONFIG = "com.newrelic.telemetry.micrometer.NewRelicRegistryConfig";

    /**
     * Before 0.6.0 the registry was {@code io.micrometer.newrelic.NewRelicRegistry}, next to Micrometer's own
     * {@code NewRelicMeterRegistry}, and its configuration {@code io.micrometer.NewRelicRegistryConfig}.
     */
    static final String LEGACY_REGISTRY = "io.micrometer.newrelic.NewRelicRegistry";
    static final String LEGACY_REGISTRY_CONFIG = "io.micrometer.NewRelicRegistryConfig";

    static final String ATTRIBUTES = "com.newrelic.telemetry.Attributes";
    static final String TELEMETRY_PACKAGE_PREFIX = "com.newrelic.telemetry.";

    static final String OTLP_CONFIG = "io.micrometer.registry.otlp.OtlpConfig";
    static final String OTLP_METER_REGISTRY = "io.micrometer.registry.otlp.OtlpMeterRegistry";
    static final String AGGREGATION_TEMPORALITY = "io.micrometer.registry.otlp.AggregationTemporality";
    static final String MICROMETER_CLOCK = "io.micrometer.core.instrument.Clock";
    static final String METER_REGISTRY_CONFIG = "io.micrometer.core.instrument.config.MeterRegistryConfig";

    static final String GROUP_ID = "com.newrelic.telemetry";
    static final String ARTIFACT_ID = "micrometer-registry-new-relic";

    /**
     * Methods {@code NewRelicRegistryConfig} declares that {@code OtlpConfig} doesn't have.
     */
    static final Set<String> CONFIG_ONLY_METHODS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "apiKey", "uri", "serviceName", "enableAuditMode", "useLicenseKey")));

    /**
     * Methods of {@code OtlpConfig} the migration writes, so a configuration must not declare them already.
     */
    static final Set<String> GENERATED_METHODS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "url", "headers", "resourceAttributes", "aggregationTemporality")));

    static final String US_OTLP_ENDPOINT = "https://otlp.nr-data.net:4318/v1/metrics";
    static final String EU_OTLP_ENDPOINT = "https://otlp.eu01.nr-data.net:4318/v1/metrics";
    static final String GOV_OTLP_ENDPOINT = "https://gov-otlp.nr-data.net:4318/v1/metrics";

    private NewRelicTypes() {
    }

    static boolean isRegistry(@Nullable JavaType type) {
        return TypeUtils.isOfClassType(type, REGISTRY) || TypeUtils.isOfClassType(type, LEGACY_REGISTRY);
    }

    static boolean isRegistryBuilder(@Nullable JavaType type) {
        return TypeUtils.isOfClassType(type, REGISTRY + "$NewRelicRegistryBuilder") ||
               TypeUtils.isOfClassType(type, LEGACY_REGISTRY + "$NewRelicRegistryBuilder");
    }

    static boolean isRegistryConfig(@Nullable JavaType type) {
        return TypeUtils.isOfClassType(type, REGISTRY_CONFIG) || TypeUtils.isOfClassType(type, LEGACY_REGISTRY_CONFIG);
    }

    static boolean isAssignableToRegistryConfig(@Nullable JavaType type) {
        return TypeUtils.isAssignableTo(REGISTRY_CONFIG, type) || TypeUtils.isAssignableTo(LEGACY_REGISTRY_CONFIG, type);
    }

    /**
     * Whether a fully qualified type name belongs to the New Relic registry or the Telemetry SDK under it.
     */
    static boolean isNewRelicTypeName(String fqn) {
        return fqn.startsWith(TELEMETRY_PACKAGE_PREFIX) ||
               fqn.equals(LEGACY_REGISTRY) || fqn.startsWith(LEGACY_REGISTRY + "$") ||
               fqn.equals(LEGACY_REGISTRY_CONFIG);
    }

    /**
     * The OTLP registry's type that replaces one of the New Relic registry's types named in a string, such as in
     * {@code @ConditionalOnClass(name = ...)}, or {@code null} for any other string.
     */
    static @Nullable String otlpTypeNamed(String name) {
        if (REGISTRY.equals(name) || LEGACY_REGISTRY.equals(name)) {
            return OTLP_METER_REGISTRY;
        } else if (REGISTRY_CONFIG.equals(name) || LEGACY_REGISTRY_CONFIG.equals(name)) {
            return OTLP_CONFIG;
        }
        return null;
    }

    /**
     * New Relic's OTLP endpoint for the region of a Metric API URI, or {@code null} when the URI isn't one of New
     * Relic's Metric API endpoints.
     */
    static @Nullable String otlpEndpointFor(String metricApiUri) {
        String uri = metricApiUri.trim().toLowerCase();
        if (uri.startsWith("https://metric-api.newrelic.com")) {
            return US_OTLP_ENDPOINT;
        } else if (uri.startsWith("https://metric-api.eu.newrelic.com")) {
            return EU_OTLP_ENDPOINT;
        } else if (uri.startsWith("https://gov-metric-api.newrelic.com")) {
            return GOV_OTLP_ENDPOINT;
        }
        return null;
    }
}
