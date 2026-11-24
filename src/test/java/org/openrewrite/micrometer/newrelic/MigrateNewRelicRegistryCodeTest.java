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

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.java.JavaParser;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.maven.Assertions.pomXml;

class MigrateNewRelicRegistryCodeTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new MigrateNewRelicRegistryCode())
          .parser(JavaParser.fromJavaVersion()
            .classpathFromResources(new InMemoryExecutionContext(),
              "micrometer-registry-new-relic-0.10", "telemetry-core", "micrometer-core-1.11",
              "micrometer-commons-1.11", "micrometer-observation-1.11", "micrometer-registry-otlp-1.11")
            .addClasspathEntry(JavaParser.dependenciesFromClasspath("spring-context").get(0)));
    }

    /**
     * The build of the code, which the migration needs to be able to change before it changes the code.
     */
    //language=xml
    private static final String POM = """
      <project>
          <modelVersion>4.0.0</modelVersion>
          <groupId>com.example</groupId>
          <artifactId>app</artifactId>
          <version>1.0.0</version>
          <dependencies>
              <dependency>
                  <groupId>io.micrometer</groupId>
                  <artifactId>micrometer-core</artifactId>
                  <version>1.14.5</version>
              </dependency>
              <dependency>
                  <groupId>com.newrelic.telemetry</groupId>
                  <artifactId>micrometer-registry-new-relic</artifactId>
                  <version>0.10.0</version>
              </dependency>
          </dependencies>
      </project>
      """;

    @DocumentExample
    @Test
    void readmeConfiguration() {
        rewriteRun(
          pomXml(POM),
          //language=java
          java(
            """
              import com.newrelic.telemetry.Attributes;
              import com.newrelic.telemetry.micrometer.NewRelicRegistry;
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;
              import io.micrometer.core.instrument.config.MeterFilter;
              import io.micrometer.core.instrument.util.NamedThreadFactory;

              import java.net.InetAddress;
              import java.net.UnknownHostException;
              import java.time.Duration;

              class NewRelicMetricsExportAutoConfiguration {

                  public NewRelicRegistryConfig newRelicConfig() {
                      return new NewRelicRegistryConfig() {
                          @Override
                          public String get(String key) {
                              return null;
                          }

                          @Override
                          public String apiKey() {
                              return System.getenv("INSERT_API_KEY");
                          }

                          @Override
                          public Duration step() {
                              return Duration.ofSeconds(5);
                          }

                          @Override
                          public String serviceName() {
                              return "My Service Name";
                          }
                      };
                  }

                  public NewRelicRegistry newRelicMeterRegistry(NewRelicRegistryConfig config) throws UnknownHostException {
                      NewRelicRegistry newRelicRegistry = NewRelicRegistry.builder(config)
                              .commonAttributes(new Attributes().put("host", InetAddress.getLocalHost().getHostName()))
                              .build();
                      newRelicRegistry.config().meterFilter(MeterFilter.ignoreTags("plz_ignore_me"));
                      newRelicRegistry.start(new NamedThreadFactory("newrelic.micrometer.registry"));
                      return newRelicRegistry;
                  }
              }
              """,
            """
              import io.micrometer.core.instrument.Clock;
              import io.micrometer.core.instrument.config.MeterFilter;
              import io.micrometer.core.instrument.util.NamedThreadFactory;
              import io.micrometer.registry.otlp.AggregationTemporality;
              import io.micrometer.registry.otlp.OtlpConfig;
              import io.micrometer.registry.otlp.OtlpMeterRegistry;

              import java.net.InetAddress;
              import java.net.UnknownHostException;
              import java.time.Duration;
              import java.util.Collections;
              import java.util.HashMap;
              import java.util.Map;

              class NewRelicMetricsExportAutoConfiguration {

                  public OtlpConfig newRelicConfig() {
                      return new OtlpConfig() {
                          @Override
                          public String get(String key) {
                              return null;
                          }

                          public String apiKey() {
                              return System.getenv("INSERT_API_KEY");
                          }

                          @Override
                          public Duration step() {
                              return Duration.ofSeconds(5);
                          }

                          public String serviceName() {
                              return "My Service Name";
                          }

                          @Override
                          public String url() {
                              return "https://otlp.nr-data.net:4318/v1/metrics";
                          }

                          @Override
                          public Map<String, String> headers() {
                              // New Relic's OTLP endpoint takes a license key, not an Insert API key
                              return Collections.singletonMap("api-key", apiKey());
                          }

                          @Override
                          public AggregationTemporality aggregationTemporality() {
                              return AggregationTemporality.DELTA;
                          }

                          @Override
                          public Map<String, String> resourceAttributes() {
                              Map<String, String> attributes = new HashMap<>(OtlpConfig.super.resourceAttributes());
                              attributes.put("instrumentation.provider", "micrometer");
                              attributes.put("service.name", serviceName());
                              return attributes;
                          }
                      };
                  }

                  public OtlpMeterRegistry newRelicMeterRegistry(OtlpConfig config) throws UnknownHostException {
                      OtlpMeterRegistry newRelicRegistry = new OtlpMeterRegistry(config, Clock.SYSTEM);
                      newRelicRegistry.config().commonTags("host", InetAddress.getLocalHost().getHostName());
                      newRelicRegistry.config().meterFilter(MeterFilter.ignoreTags("plz_ignore_me"));
                      newRelicRegistry.start(new NamedThreadFactory("newrelic.micrometer.registry"));
                      return newRelicRegistry;
                  }
              }
              """
          )
        );
    }

    @Test
    void legacyPackageWithConfiguredUriAndLicenseKey() {
        rewriteRun(
          spec -> spec.parser(JavaParser.fromJavaVersion()
            .classpathFromResources(new InMemoryExecutionContext(),
              "micrometer-registry-new-relic-0.5", "telemetry-0.4", "micrometer-core-1.11",
              "micrometer-commons-1.11", "micrometer-observation-1.11", "micrometer-registry-otlp-1.11")),
          pomXml(POM),
          //language=java
          java(
            """
              import io.micrometer.NewRelicRegistryConfig;
              import io.micrometer.newrelic.NewRelicRegistry;

              class MicrometerConfig {
                  NewRelicRegistryConfig newRelicConfig(String apiKey, String serviceName) {
                      return new NewRelicRegistryConfig() {
                          @Override
                          public String get(String key) {
                              return null;
                          }

                          @Override
                          public String apiKey() {
                              return apiKey;
                          }

                          @Override
                          public String uri() {
                              return System.getenv("NEW_RELIC_METRIC_URI");
                          }

                          @Override
                          public String serviceName() {
                              return serviceName;
                          }

                          @Override
                          public boolean enableAuditMode() {
                              return false;
                          }
                      };
                  }

                  NewRelicRegistry newRelicMeterRegistry(NewRelicRegistryConfig config) {
                      return NewRelicRegistry.builder(config).build();
                  }
              }
              """,
            """
              import io.micrometer.core.instrument.Clock;
              import io.micrometer.registry.otlp.AggregationTemporality;
              import io.micrometer.registry.otlp.OtlpConfig;
              import io.micrometer.registry.otlp.OtlpMeterRegistry;

              import java.util.Collections;
              import java.util.HashMap;
              import java.util.Map;

              class MicrometerConfig {
                  OtlpConfig newRelicConfig(String apiKey, String serviceName) {
                      return new OtlpConfig() {
                          @Override
                          public String get(String key) {
                              return null;
                          }

                          public String apiKey() {
                              return apiKey;
                          }

                          public String uri() {
                              return System.getenv("NEW_RELIC_METRIC_URI");
                          }

                          public String serviceName() {
                              return serviceName;
                          }

                          @Override
                          public String url() {
                              // New Relic's OTLP endpoint in the region of the configured Metric API URI
                              String metricApiUri = uri();
                              if (metricApiUri != null && metricApiUri.contains("metric-api.eu.")) {
                                  return "https://otlp.eu01.nr-data.net:4318/v1/metrics";
                              }
                              if (metricApiUri != null && metricApiUri.contains("gov-metric-api.")) {
                                  return "https://gov-otlp.nr-data.net:4318/v1/metrics";
                              }
                              return "https://otlp.nr-data.net:4318/v1/metrics";
                          }

                          @Override
                          public Map<String, String> headers() {
                              // New Relic's OTLP endpoint takes a license key, not an Insert API key
                              return Collections.singletonMap("api-key", apiKey());
                          }

                          @Override
                          public AggregationTemporality aggregationTemporality() {
                              return AggregationTemporality.DELTA;
                          }

                          @Override
                          public Map<String, String> resourceAttributes() {
                              Map<String, String> attributes = new HashMap<>(OtlpConfig.super.resourceAttributes());
                              attributes.put("instrumentation.provider", "micrometer");
                              String serviceName = serviceName();
                              if (serviceName != null) {
                                  attributes.put("service.name", serviceName);
                              }
                              return attributes;
                          }
                      };
                  }

                  OtlpMeterRegistry newRelicMeterRegistry(OtlpConfig config) {
                      return new OtlpMeterRegistry(config, Clock.SYSTEM);
                  }
              }
              """
          )
        );
    }

    @Test
    void customHttpSenderLeavesTheRepositoryAlone() {
        rewriteRun(
          pomXml(POM),
          //language=java
          java(
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistry;
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;
              import io.micrometer.core.ipc.http.HttpSender;

              class Supplier {
                  NewRelicRegistry registry(NewRelicRegistryConfig config, HttpSender sender) {
                      return new NewRelicRegistry.NewRelicRegistryBuilder(config).httpSender(sender).build();
                  }
              }
              """,
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistry;
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;
              import io.micrometer.core.ipc.http.HttpSender;

              class Supplier {
                  NewRelicRegistry registry(NewRelicRegistryConfig config, HttpSender sender) {
                      return /*~~(Not migrated to the OTLP registry: `httpSender(..)` has no counterpart on Micrometer's OTLP registry)~~>*/new NewRelicRegistry.NewRelicRegistryBuilder(config).httpSender(sender).build();
                  }
              }
              """
          ),
          //language=java
          java(
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistry;
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              class Other {
                  NewRelicRegistry registry(NewRelicRegistryConfig config) {
                      return NewRelicRegistry.builder(config).build();
                  }
              }
              """
          )
        );
    }

    @Test
    void configMethodCalledFromOutside() {
        rewriteRun(
          pomXml(POM),
          //language=java
          java(
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              class Logger {
                  String describe(NewRelicRegistryConfig config) {
                      return config.serviceName();
                  }
              }
              """,
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              class Logger {
                  String describe(NewRelicRegistryConfig config) {
                      return /*~~(Not migrated to the OTLP registry: `OtlpConfig` has no `serviceName()`)~~>*/config.serviceName();
                  }
              }
              """
          )
        );
    }

    @Test
    void namedConfigurationReadingProperties() {
        rewriteRun(
          pomXml(POM),
          //language=java
          java(
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              import java.util.Map;

              class PropertiesConfig implements NewRelicRegistryConfig {
                  private final Map<String, String> properties;

                  PropertiesConfig(Map<String, String> properties) {
                      this.properties = properties;
                  }

                  @Override
                  public String get(String key) {
                      return properties.get(key);
                  }

                  @Override
                  public boolean useLicenseKey() {
                      return true;
                  }
              }
              """,
            """
              import io.micrometer.registry.otlp.AggregationTemporality;
              import io.micrometer.registry.otlp.OtlpConfig;

              import java.util.Collections;
              import java.util.HashMap;
              import java.util.Map;

              class PropertiesConfig implements OtlpConfig {
                  private final Map<String, String> properties;

                  PropertiesConfig(Map<String, String> properties) {
                      this.properties = properties;
                  }

                  @Override
                  public String get(String key) {
                      return properties.get(key);
                  }

                  @Override
                  public String prefix() {
                      return "newrelic";
                  }

                  @Override
                  public String url() {
                      // New Relic's OTLP endpoint in the region of the configured Metric API URI
                      String metricApiUri = get(prefix() + ".uri");
                      if (metricApiUri != null && metricApiUri.contains("metric-api.eu.")) {
                          return "https://otlp.eu01.nr-data.net:4318/v1/metrics";
                      }
                      if (metricApiUri != null && metricApiUri.contains("gov-metric-api.")) {
                          return "https://gov-otlp.nr-data.net:4318/v1/metrics";
                      }
                      return "https://otlp.nr-data.net:4318/v1/metrics";
                  }

                  @Override
                  public Map<String, String> headers() {
                      return Collections.singletonMap("api-key", get(prefix() + ".apiKey"));
                  }

                  @Override
                  public AggregationTemporality aggregationTemporality() {
                      return AggregationTemporality.DELTA;
                  }

                  @Override
                  public Map<String, String> resourceAttributes() {
                      Map<String, String> attributes = new HashMap<>(OtlpConfig.super.resourceAttributes());
                      attributes.put("instrumentation.provider", "micrometer");
                      return attributes;
                  }
              }
              """
          )
        );
    }

    @Test
    void euEndpointLiteral() {
        rewriteRun(
          pomXml(POM),
          //language=java
          java(
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              class Config {
                  NewRelicRegistryConfig config() {
                      return new NewRelicRegistryConfig() {
                          @Override
                          public String get(String key) {
                              return null;
                          }

                          @Override
                          public String apiKey() {
                              return "key";
                          }

                          @Override
                          public String uri() {
                              return "https://metric-api.eu.newrelic.com/metric/v1";
                          }
                      };
                  }
              }
              """,
            """
              import io.micrometer.registry.otlp.AggregationTemporality;
              import io.micrometer.registry.otlp.OtlpConfig;

              import java.util.Collections;
              import java.util.HashMap;
              import java.util.Map;

              class Config {
                  OtlpConfig config() {
                      return new OtlpConfig() {
                          @Override
                          public String get(String key) {
                              return null;
                          }

                          public String apiKey() {
                              return "key";
                          }

                          public String uri() {
                              return "https://metric-api.eu.newrelic.com/metric/v1";
                          }

                          @Override
                          public String url() {
                              return "https://otlp.eu01.nr-data.net:4318/v1/metrics";
                          }

                          @Override
                          public Map<String, String> headers() {
                              // New Relic's OTLP endpoint takes a license key, not an Insert API key
                              return Collections.singletonMap("api-key", apiKey());
                          }

                          @Override
                          public AggregationTemporality aggregationTemporality() {
                              return AggregationTemporality.DELTA;
                          }

                          @Override
                          public Map<String, String> resourceAttributes() {
                              Map<String, String> attributes = new HashMap<>(OtlpConfig.super.resourceAttributes());
                              attributes.put("instrumentation.provider", "micrometer");
                              return attributes;
                          }
                      };
                  }
              }
              """
          )
        );
    }

    @Test
    void oneLineMethodsStayTogether() {
        rewriteRun(
          pomXml(POM),
          //language=java
          java(
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              import java.time.Duration;

              class Config {
                  NewRelicRegistryConfig config(String licenseKey) {
                      return new NewRelicRegistryConfig() {
                          @Override public String get(String key) { return null; }
                          @Override public String apiKey()        { return licenseKey; }
                          @Override public Duration step()        { return Duration.ofSeconds(30); }
                      };
                  }
              }
              """,
            """
              import io.micrometer.registry.otlp.AggregationTemporality;
              import io.micrometer.registry.otlp.OtlpConfig;

              import java.time.Duration;
              import java.util.Collections;
              import java.util.HashMap;
              import java.util.Map;

              class Config {
                  OtlpConfig config(String licenseKey) {
                      return new OtlpConfig() {
                          @Override public String get(String key) { return null; }
                          public String apiKey()        { return licenseKey; }
                          @Override public Duration step()        { return Duration.ofSeconds(30); }

                          @Override
                          public String url() {
                              return "https://otlp.nr-data.net:4318/v1/metrics";
                          }

                          @Override
                          public Map<String, String> headers() {
                              // New Relic's OTLP endpoint takes a license key, not an Insert API key
                              return Collections.singletonMap("api-key", apiKey());
                          }

                          @Override
                          public AggregationTemporality aggregationTemporality() {
                              return AggregationTemporality.DELTA;
                          }

                          @Override
                          public Map<String, String> resourceAttributes() {
                              Map<String, String> attributes = new HashMap<>(OtlpConfig.super.resourceAttributes());
                              attributes.put("instrumentation.provider", "micrometer");
                              return attributes;
                          }
                      };
                  }
              }
              """
          )
        );
    }

    @Test
    void noChangeWithoutNewRelic() {
        rewriteRun(
          pomXml(POM),
          //language=java
          java(
            """
              import io.micrometer.core.instrument.Clock;

              class Unrelated {
                  Clock clock = Clock.SYSTEM;
              }
              """
          )
        );
    }

    @Test
    void commonAttributesOfAFieldInitializerAreMarked() {
        rewriteRun(
          pomXml(POM),
          //language=java
          java(
            """
              import com.newrelic.telemetry.Attributes;
              import com.newrelic.telemetry.micrometer.NewRelicRegistry;
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              class Metrics {
                  private final NewRelicRegistry registry = NewRelicRegistry.builder(config())
                          .commonAttributes(new Attributes().put("app", "shop"))
                          .build();

                  static NewRelicRegistryConfig config() {
                      return null;
                  }
              }
              """,
            """
              import com.newrelic.telemetry.Attributes;
              import com.newrelic.telemetry.micrometer.NewRelicRegistry;
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              class Metrics {
                  private final NewRelicRegistry registry = /*~~(Not migrated to the OTLP registry: the common attributes are only migrated where a statement in a block of code assigns the registry to a variable)~~>*/NewRelicRegistry.builder(config())
                          .commonAttributes(new Attributes().put("app", "shop"))
                          .build();

                  static NewRelicRegistryConfig config() {
                      return null;
                  }
              }
              """
          )
        );
    }

    @Test
    void configurationAsLambdaOrMethodReferenceIsMarked() {
        rewriteRun(
          pomXml(POM),
          //language=java
          java(
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              import java.util.Map;

              class FromMap {
                  NewRelicRegistryConfig config(Map<String, String> properties) {
                      return properties::get;
                  }
              }
              """,
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              import java.util.Map;

              class FromMap {
                  NewRelicRegistryConfig config(Map<String, String> properties) {
                      return /*~~(Not migrated to the OTLP registry: a method reference implements `NewRelicRegistryConfig`)~~>*/properties::get;
                  }
              }
              """
          ),
          //language=java
          java(
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              class FromEnvironment {
                  NewRelicRegistryConfig config() {
                      return key -> System.getenv(key.replace('.', '_').toUpperCase());
                  }
              }
              """,
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              class FromEnvironment {
                  NewRelicRegistryConfig config() {
                      return /*~~(Not migrated to the OTLP registry: a lambda implements `NewRelicRegistryConfig`)~~>*/key -> System.getenv(key.replace('.', '_').toUpperCase());
                  }
              }
              """
          )
        );
    }

    @Test
    void configurationInheritingGetReadsNewRelicProperties() {
        rewriteRun(
          pomXml(POM),
          //language=java
          java(
            """
              import java.util.Properties;

              class PropertiesBase {
                  private final Properties properties = new Properties();

                  public String get(String key) {
                      return properties.getProperty(key);
                  }
              }
              """
          ),
          //language=java
          java(
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              class NewRelicConfig extends PropertiesBase implements NewRelicRegistryConfig {
                  @Override
                  public String serviceName() {
                      return "shop";
                  }
              }
              """,
            """
              import io.micrometer.registry.otlp.AggregationTemporality;
              import io.micrometer.registry.otlp.OtlpConfig;

              import java.util.Collections;
              import java.util.HashMap;
              import java.util.Map;

              class NewRelicConfig extends PropertiesBase implements OtlpConfig {
                  public String serviceName() {
                      return "shop";
                  }

                  @Override
                  public String prefix() {
                      return "newrelic";
                  }

                  @Override
                  public String url() {
                      // New Relic's OTLP endpoint in the region of the configured Metric API URI
                      String metricApiUri = get(prefix() + ".uri");
                      if (metricApiUri != null && metricApiUri.contains("metric-api.eu.")) {
                          return "https://otlp.eu01.nr-data.net:4318/v1/metrics";
                      }
                      if (metricApiUri != null && metricApiUri.contains("gov-metric-api.")) {
                          return "https://gov-otlp.nr-data.net:4318/v1/metrics";
                      }
                      return "https://otlp.nr-data.net:4318/v1/metrics";
                  }

                  @Override
                  public Map<String, String> headers() {
                      // New Relic's OTLP endpoint takes a license key, not an Insert API key
                      return Collections.singletonMap("api-key", get(prefix() + ".apiKey"));
                  }

                  @Override
                  public AggregationTemporality aggregationTemporality() {
                      return AggregationTemporality.DELTA;
                  }

                  @Override
                  public Map<String, String> resourceAttributes() {
                      Map<String, String> attributes = new HashMap<>(OtlpConfig.super.resourceAttributes());
                      attributes.put("instrumentation.provider", "micrometer");
                      attributes.put("service.name", serviceName());
                      return attributes;
                  }
              }
              """
          )
        );
    }

    @Test
    void configurationInheritingUriIsMarked() {
        rewriteRun(
          pomXml(POM),
          //language=java
          java(
            """
              class EuropeanEndpoint {
                  public String uri() {
                      return "https://metric-api.eu.newrelic.com/metric/v1";
                  }
              }
              """
          ),
          //language=java
          java(
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              class NewRelicConfig extends EuropeanEndpoint implements NewRelicRegistryConfig {
                  @Override
                  public String get(String key) {
                      return null;
                  }
              }
              """,
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              /*~~(Not migrated to the OTLP registry: the configuration inherits `uri()` from `EuropeanEndpoint`)~~>*/class NewRelicConfig extends EuropeanEndpoint implements NewRelicRegistryConfig {
                  @Override
                  public String get(String key) {
                      return null;
                  }
              }
              """
          )
        );
    }

    @Test
    void licenseKeyFlagThatIsCalledStays() {
        rewriteRun(
          pomXml(POM),
          //language=java
          java(
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              class LicenseKeyConfig implements NewRelicRegistryConfig {
                  @Override
                  public String get(String key) {
                      return null;
                  }

                  @Override
                  public String apiKey() {
                      return System.getenv("NEW_RELIC_LICENSE_KEY");
                  }

                  @Override
                  public boolean useLicenseKey() {
                      return true;
                  }
              }
              """,
            """
              import io.micrometer.registry.otlp.AggregationTemporality;
              import io.micrometer.registry.otlp.OtlpConfig;

              import java.util.Collections;
              import java.util.HashMap;
              import java.util.Map;

              class LicenseKeyConfig implements OtlpConfig {
                  @Override
                  public String get(String key) {
                      return null;
                  }

                  public String apiKey() {
                      return System.getenv("NEW_RELIC_LICENSE_KEY");
                  }

                  public boolean useLicenseKey() {
                      return true;
                  }

                  @Override
                  public String url() {
                      return "https://otlp.nr-data.net:4318/v1/metrics";
                  }

                  @Override
                  public Map<String, String> headers() {
                      return Collections.singletonMap("api-key", apiKey());
                  }

                  @Override
                  public AggregationTemporality aggregationTemporality() {
                      return AggregationTemporality.DELTA;
                  }

                  @Override
                  public Map<String, String> resourceAttributes() {
                      Map<String, String> attributes = new HashMap<>(OtlpConfig.super.resourceAttributes());
                      attributes.put("instrumentation.provider", "micrometer");
                      return attributes;
                  }
              }
              """
          ),
          //language=java
          java(
            """
              class Startup {
                  String keyKind(LicenseKeyConfig config) {
                      return config.useLicenseKey() ? "license key" : "Insert API key";
                  }
              }
              """
          )
        );
    }

    @Test
    void beanDeclaredAsMeterRegistryIsDeclaredAsTheOtlpRegistry() {
        rewriteRun(
          pomXml(POM),
          //language=java
          java(
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistry;
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;
              import io.micrometer.core.instrument.MeterRegistry;
              import org.springframework.context.annotation.Bean;

              class MetricsConfiguration {
                  @Bean
                  MeterRegistry newRelicMeterRegistry(NewRelicRegistryConfig config) {
                      NewRelicRegistry registry = NewRelicRegistry.builder(config).build();
                      return registry;
                  }
              }
              """,
            """
              import io.micrometer.core.instrument.Clock;
              import io.micrometer.registry.otlp.OtlpConfig;
              import io.micrometer.registry.otlp.OtlpMeterRegistry;
              import org.springframework.context.annotation.Bean;

              class MetricsConfiguration {
                  @Bean
                  OtlpMeterRegistry newRelicMeterRegistry(OtlpConfig config) {
                      OtlpMeterRegistry registry = new OtlpMeterRegistry(config, Clock.SYSTEM);
                      return registry;
                  }
              }
              """
          )
        );
    }

    @Test
    void registryUsedAsStepMeterRegistryIsMarked() {
        rewriteRun(
          pomXml(POM),
          //language=java
          java(
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistry;
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;
              import io.micrometer.core.instrument.step.StepMeterRegistry;

              class Metrics {
                  StepMeterRegistry registry(NewRelicRegistryConfig config) {
                      return NewRelicRegistry.builder(config).build();
                  }
              }
              """,
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistry;
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;
              import io.micrometer.core.instrument.step.StepMeterRegistry;

              class Metrics {
                  /*~~(Not migrated to the OTLP registry: the registry is used as a `StepMeterRegistry`, which `OtlpMeterRegistry` isn't)~~>*/StepMeterRegistry registry(NewRelicRegistryConfig config) {
                      return NewRelicRegistry.builder(config).build();
                  }
              }
              """
          )
        );
    }
    @Test
    void anonymousSubclassOfAConfigurationOverridingApiKeyIsMarked() {
        rewriteRun(
          pomXml(POM),
          //language=java
          java(
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              import java.time.Duration;

              abstract class BaseNewRelicConfig implements NewRelicRegistryConfig {
                  @Override
                  public String get(String key) {
                      return null;
                  }

                  @Override
                  public Duration step() {
                      return Duration.ofSeconds(30);
                  }
              }
              """
          ),
          //language=java
          java(
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistry;
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              class Metrics {
                  NewRelicRegistry registry(String apiKey) {
                      NewRelicRegistryConfig config = new BaseNewRelicConfig() {
                          @Override
                          public String apiKey() {
                              return apiKey;
                          }
                      };
                      return NewRelicRegistry.builder(config).build();
                  }
              }
              """,
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistry;
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              class Metrics {
                  NewRelicRegistry registry(String apiKey) {
                      NewRelicRegistryConfig config = /*~~(Not migrated to the OTLP registry: extends an implementation of `NewRelicRegistryConfig` and overrides `apiKey()`)~~>*/new BaseNewRelicConfig() {
                          @Override
                          public String apiKey() {
                              return apiKey;
                          }
                      };
                      return NewRelicRegistry.builder(config).build();
                  }
              }
              """
          )
        );
    }

    @Test
    void recordComponentsAnswerTheApiKeyAndServiceName() {
        rewriteRun(
          pomXml(POM),
          //language=java
          java(
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              record NewRelicSettings(String apiKey, String serviceName) implements NewRelicRegistryConfig {
                  @Override
                  public String get(String key) {
                      return null;
                  }
              }
              """,
            """
              import io.micrometer.registry.otlp.AggregationTemporality;
              import io.micrometer.registry.otlp.OtlpConfig;

              import java.util.Collections;
              import java.util.HashMap;
              import java.util.Map;

              record NewRelicSettings(String apiKey, String serviceName) implements OtlpConfig {
                  @Override
                  public String get(String key) {
                      return null;
                  }

                  @Override
                  public String url() {
                      return "https://otlp.nr-data.net:4318/v1/metrics";
                  }

                  @Override
                  public Map<String, String> headers() {
                      // New Relic's OTLP endpoint takes a license key, not an Insert API key
                      return Collections.singletonMap("api-key", apiKey());
                  }

                  @Override
                  public AggregationTemporality aggregationTemporality() {
                      return AggregationTemporality.DELTA;
                  }

                  @Override
                  public Map<String, String> resourceAttributes() {
                      Map<String, String> attributes = new HashMap<>(OtlpConfig.super.resourceAttributes());
                      attributes.put("instrumentation.provider", "micrometer");
                      String serviceName = serviceName();
                      if (serviceName != null) {
                          attributes.put("service.name", serviceName);
                      }
                      return attributes;
                  }
              }
              """
          )
        );
    }

    @Test
    void configurationUsedAsStepRegistryConfigIsMarked() {
        rewriteRun(
          pomXml(POM),
          //language=java
          java(
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistry;
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;
              import io.micrometer.core.instrument.step.StepRegistryConfig;

              import java.time.Duration;

              class Metrics {
                  NewRelicRegistry registry(NewRelicRegistryConfig config) {
                      log(config);
                      return NewRelicRegistry.builder(config).build();
                  }

                  static void log(StepRegistryConfig config) {
                      Duration step = config.step();
                      System.out.println("Publishing every " + step);
                  }
              }
              """,
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistry;
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;
              import io.micrometer.core.instrument.step.StepRegistryConfig;

              import java.time.Duration;

              class Metrics {
                  NewRelicRegistry registry(NewRelicRegistryConfig config) {
                      /*~~(Not migrated to the OTLP registry: the configuration is used as a `StepRegistryConfig`, which `OtlpConfig` isn't)~~>*/log(config);
                      return NewRelicRegistry.builder(config).build();
                  }

                  static void log(StepRegistryConfig config) {
                      Duration step = config.step();
                      System.out.println("Publishing every " + step);
                  }
              }
              """
          )
        );
    }

    @Test
    void registryClassNamedInAStringIsNotLeftBehind() {
        rewriteRun(
          pomXml(POM),
          //language=java
          java(
            """
              package org.springframework.boot.autoconfigure.condition;

              import java.lang.annotation.Retention;
              import java.lang.annotation.RetentionPolicy;

              @Retention(RetentionPolicy.RUNTIME)
              public @interface ConditionalOnClass {
                  Class<?>[] value() default {};

                  String[] name() default {};
              }
              """
          ),
          //language=java
          java(
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistry;
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;
              import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;

              @ConditionalOnClass(name = "com.newrelic.telemetry.micrometer.NewRelicRegistry")
              class NewRelicMetricsConfiguration {
                  NewRelicRegistry registry(NewRelicRegistryConfig config) {
                      return NewRelicRegistry.builder(config).build();
                  }
              }
              """,
            spec -> spec.after(actual -> {
                org.assertj.core.api.Assertions.assertThat(
                    !actual.contains("\"com.newrelic.telemetry.micrometer.NewRelicRegistry\"") ||
                    actual.contains("Not migrated to the OTLP registry: "))
                  .as("the configuration is gated on a class the migration removes from the classpath:%n%s", actual)
                  .isTrue();
                return actual;
            })
          )
        );
    }

    @Test
    void subclassInAnotherFileOverridingApiKeyIsMarked() {
        rewriteRun(
          pomXml(POM),
          //language=java
          java(
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              public abstract class AbstractNewRelicConfig implements NewRelicRegistryConfig {
                  @Override
                  public String get(String key) {
                      return null;
                  }
              }
              """
          ),
          //language=java
          java(
            """
              public class ProductionNewRelicConfig extends AbstractNewRelicConfig {
                  @Override
                  public String apiKey() {
                      return System.getenv("NEW_RELIC_LICENSE_KEY");
                  }
              }
              """,
            """
              /*~~(Not migrated to the OTLP registry: extends an implementation of `NewRelicRegistryConfig` and overrides `apiKey()`)~~>*/public class ProductionNewRelicConfig extends AbstractNewRelicConfig {
                  @Override
                  public String apiKey() {
                      return System.getenv("NEW_RELIC_LICENSE_KEY");
                  }
              }
              """
          ),
          //language=java
          java(
            """
              import com.newrelic.telemetry.micrometer.NewRelicRegistry;

              class Metrics {
                  NewRelicRegistry registry() {
                      return NewRelicRegistry.builder(new ProductionNewRelicConfig()).build();
                  }
              }
              """
          )
        );
    }
}
