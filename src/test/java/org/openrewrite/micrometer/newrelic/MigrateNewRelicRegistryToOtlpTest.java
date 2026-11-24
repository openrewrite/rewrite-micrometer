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
import org.openrewrite.kotlin.KotlinParser;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.buildGradleKts;
import static org.openrewrite.gradle.Assertions.settingsGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.java.Assertions.mavenProject;
import static org.openrewrite.java.Assertions.srcMainJava;
import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.kotlin.Assertions.kotlin;
import static org.openrewrite.kotlin.Assertions.srcMainKotlin;
import static org.openrewrite.maven.Assertions.pomXml;
import static org.openrewrite.properties.Assertions.properties;
import static org.openrewrite.test.SourceSpecs.other;
import static org.openrewrite.test.SourceSpecs.text;

class MigrateNewRelicRegistryToOtlpTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipeFromResources("org.openrewrite.micrometer.newrelic.MigrateNewRelicRegistryToOtlp")
          .parser(JavaParser.fromJavaVersion()
            .classpathFromResources(new InMemoryExecutionContext(),
              "micrometer-registry-new-relic-0.10", "telemetry-core", "micrometer-core-1.11",
              "micrometer-commons-1.11", "micrometer-observation-1.11", "micrometer-registry-otlp-1.11")
            .addClasspathEntry(JavaParser.dependenciesFromClasspath("spring-context").get(0)));
    }

    //language=java
    private static final String REGISTRY_BEFORE = """
      import com.newrelic.telemetry.micrometer.NewRelicRegistry;
      import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

      class Metrics {
          NewRelicRegistry registry(NewRelicRegistryConfig config) {
              return NewRelicRegistry.builder(config).build();
          }
      }
      """;

    //language=java
    private static final String REGISTRY_AFTER = """
      import io.micrometer.core.instrument.Clock;
      import io.micrometer.registry.otlp.OtlpConfig;
      import io.micrometer.registry.otlp.OtlpMeterRegistry;

      class Metrics {
          OtlpMeterRegistry registry(OtlpConfig config) {
              return new OtlpMeterRegistry(config, Clock.SYSTEM);
          }
      }
      """;

    //language=java
    private static final String BEAN_BEFORE = """
      import com.newrelic.telemetry.micrometer.NewRelicRegistry;
      import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;
      import org.springframework.context.annotation.Bean;
      import org.springframework.context.annotation.Configuration;

      @Configuration
      class MetricsConfiguration {
          @Bean
          NewRelicRegistry newRelicMeterRegistry(NewRelicRegistryConfig config) {
              return NewRelicRegistry.builder(config).build();
          }
      }
      """;

    //language=java
    private static final String BEAN_AFTER = """
      import io.micrometer.core.instrument.Clock;
      import io.micrometer.registry.otlp.OtlpConfig;
      import io.micrometer.registry.otlp.OtlpMeterRegistry;
      import org.springframework.context.annotation.Bean;
      import org.springframework.context.annotation.Configuration;

      @Configuration
      class MetricsConfiguration {
          @Bean
          OtlpMeterRegistry newRelicMeterRegistry(OtlpConfig config) {
              return new OtlpMeterRegistry(config, Clock.SYSTEM);
          }
      }
      """;

    @DocumentExample
    @Test
    void springBoot3ManagesTheOtlpRegistry() {
        rewriteRun(
          mavenProject("app",
            srcMainJava(java(BEAN_BEFORE, BEAN_AFTER)),
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>3.1.2</version>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <properties>
                        <micrometer-registry-new-relic.version>0.10.0</micrometer-registry-new-relic.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>com.newrelic.telemetry</groupId>
                            <artifactId>micrometer-registry-new-relic</artifactId>
                            <version>${micrometer-registry-new-relic.version}</version>
                        </dependency>
                    </dependencies>
                </project>
                """,
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>3.1.2</version>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-otlp</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void springBoot3RegistryThatIsNoBeanLeavesTheRepositoryAlone() {
        rewriteRun(
          mavenProject("app",
            srcMainJava(java(
              """
                import com.newrelic.telemetry.micrometer.NewRelicRegistry;
                import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;
                import io.micrometer.core.instrument.Metrics;

                class MetricsSetup {
                    void register(NewRelicRegistryConfig config) {
                        Metrics.addRegistry(NewRelicRegistry.builder(config).build());
                    }
                }
                """,
              """
                /*~~(Not migrated to the OTLP registry: `app/src/main/java/MetricsSetup.java` builds the registry outside a `@Bean` method that returns it, so Spring Boot 3 would set up an OTLP registry of its own next to it)~~>*/import com.newrelic.telemetry.micrometer.NewRelicRegistry;
                /*~~(Not migrated to the OTLP registry: `app/src/main/java/MetricsSetup.java` builds the registry outside a `@Bean` method that returns it, so Spring Boot 3 would set up an OTLP registry of its own next to it)~~>*/import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;
                import io.micrometer.core.instrument.Metrics;

                class MetricsSetup {
                    void register(NewRelicRegistryConfig config) {
                        Metrics.addRegistry(NewRelicRegistry.builder(config).build());
                    }
                }
                """
            )),
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>3.1.2</version>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>com.newrelic.telemetry</groupId>
                            <artifactId>micrometer-registry-new-relic</artifactId>
                            <version>0.10.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void springBoot2GetsMicrometer112() {
        rewriteRun(
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>2.5.5</version>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>com.newrelic.telemetry</groupId>
                            <artifactId>micrometer-registry-new-relic</artifactId>
                            <version>0.7.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """,
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>2.5.5</version>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <properties>
                        <micrometer.version>1.12.13</micrometer.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-otlp</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void springBoot2VersionPropertyOfTheNewRelicRegistryIsRemoved() {
        rewriteRun(
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>2.4.1</version>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <properties>
                        <java.version>1.8</java.version>
                        <micrometer-registry-new-relic.version>0.8.0</micrometer-registry-new-relic.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>com.newrelic.telemetry</groupId>
                            <artifactId>micrometer-registry-new-relic</artifactId>
                            <version>${micrometer-registry-new-relic.version}</version>
                        </dependency>
                    </dependencies>
                </project>
                """,
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>2.4.1</version>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <properties>
                        <java.version>1.8</java.version>
                        <micrometer.version>1.12.13</micrometer.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-otlp</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void springBoot21ManagesNoOtlpRegistry() {
        rewriteRun(
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>2.1.4.RELEASE</version>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>com.newrelic.telemetry</groupId>
                            <artifactId>micrometer-registry-new-relic</artifactId>
                            <version>0.4.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """,
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>2.1.4.RELEASE</version>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <properties>
                        <micrometer.version>1.12.13</micrometer.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-otlp</artifactId>
                            <version>1.12.13</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void managedVersionInARepositoryThatDoesNotUseTheRegistryStays() {
        rewriteRun(
          mavenProject("parent",
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1.0.0</version>
                    <packaging>pom</packaging>
                    <properties>
                        <new-relic.version>0.10.0</new-relic.version>
                    </properties>
                    <dependencyManagement>
                        <dependencies>
                            <dependency>
                                <groupId>com.newrelic.telemetry</groupId>
                                <artifactId>micrometer-registry-new-relic</artifactId>
                                <version>${new-relic.version}</version>
                            </dependency>
                        </dependencies>
                    </dependencyManagement>
                </project>
                """
            )
          )
        );
    }

    @Test
    void unusedDependencyIsRemoved() {
        rewriteRun(
          mavenProject("app",
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <properties>
                        <micrometer-registry-new-relic.version>0.10.0</micrometer-registry-new-relic.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-core</artifactId>
                            <version>1.14.5</version>
                        </dependency>
                <!--
                        <dependency>
                            <groupId>io.zipkin.reporter2</groupId>
                            <artifactId>zipkin-reporter-brave</artifactId>
                        </dependency>
                -->
                        <dependency>
                            <groupId>com.newrelic.telemetry</groupId>
                            <artifactId>micrometer-registry-new-relic</artifactId>
                            <version>${micrometer-registry-new-relic.version}</version>
                        </dependency>
                        <!-- New Relic -->
                        <dependency>
                            <groupId>com.newrelic.telemetry</groupId>
                            <artifactId>micrometer-registry-new-relic</artifactId>
                            <version>${micrometer-registry-new-relic.version}</version>
                            <scope>test</scope>
                        </dependency>
                    </dependencies>
                </project>
                """,
              """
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
                <!--
                        <dependency>
                            <groupId>io.zipkin.reporter2</groupId>
                            <artifactId>zipkin-reporter-brave</artifactId>
                        </dependency>
                -->
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void plainProjectGetsTheOtlpRegistryInMicrometerVersion() {
        rewriteRun(
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=xml
            pomXml(
              """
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
                """,
              """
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
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-otlp</artifactId>
                            <version>1.14.5</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void unsupportedUseLeavesTheBuildAlone() {
        rewriteRun(
          mavenProject("app",
            srcMainJava(
              //language=java
              java(
                """
                  import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

                  class Logger {
                      String describe(NewRelicRegistryConfig config) {
                          return config.apiKey();
                      }
                  }
                  """,
                """
                  import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

                  class Logger {
                      String describe(NewRelicRegistryConfig config) {
                          return /*~~(Not migrated to the OTLP registry: `OtlpConfig` has no `apiKey()`)~~>*/config.apiKey();
                      }
                  }
                  """
              )
            ),
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <dependencies>
                        <dependency>
                            <groupId>com.newrelic.telemetry</groupId>
                            <artifactId>micrometer-registry-new-relic</artifactId>
                            <version>0.10.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void springBoot2GradleBuildGetsMicrometer112() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=groovy
            buildGradle(
              """
                plugins {
                    id 'java'
                    id 'io.spring.dependency-management' version '1.1.7'
                }

                repositories {
                    mavenCentral()
                }

                dependencyManagement {
                    imports {
                        mavenBom 'org.springframework.boot:spring-boot-dependencies:2.6.7'
                    }
                }

                dependencies {
                    implementation 'org.springframework.boot:spring-boot-starter-actuator'
                    implementation 'com.newrelic.telemetry:micrometer-registry-new-relic:0.10.0'
                }
                """,
              """
                plugins {
                    id 'java'
                    id 'io.spring.dependency-management' version '1.1.7'
                }

                repositories {
                    mavenCentral()
                }

                dependencyManagement {
                    imports {
                        mavenBom 'org.springframework.boot:spring-boot-dependencies:2.6.7'
                    }
                }

                dependencies {
                    implementation 'org.springframework.boot:spring-boot-starter-actuator'
                    implementation 'io.micrometer:micrometer-registry-otlp:1.12.13'
                }
                """
            ),
            properties(
              null,
              "micrometer.version=1.12.13",
              spec -> spec.path("gradle.properties")
            ),
            properties(
              "spring.application.name=app",
              spec -> spec.path("application.properties")
            )
          )
        );
    }

    @Test
    void springBoot3GradleBuildLeavesTheVersionToDependencyManagement() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          mavenProject("app",
            srcMainJava(java(BEAN_BEFORE, BEAN_AFTER)),
            //language=groovy
            buildGradle(
              """
                plugins {
                    id 'java'
                    id 'io.spring.dependency-management' version '1.1.7'
                }

                repositories {
                    mavenCentral()
                }

                dependencyManagement {
                    imports {
                        mavenBom 'org.springframework.boot:spring-boot-dependencies:3.3.5'
                    }
                }

                dependencies {
                    implementation 'org.springframework.boot:spring-boot-starter-actuator'
                    implementation 'com.newrelic.telemetry:micrometer-registry-new-relic:0.10.0'
                }
                """,
              """
                plugins {
                    id 'java'
                    id 'io.spring.dependency-management' version '1.1.7'
                }

                repositories {
                    mavenCentral()
                }

                dependencyManagement {
                    imports {
                        mavenBom 'org.springframework.boot:spring-boot-dependencies:3.3.5'
                    }
                }

                dependencies {
                    implementation 'org.springframework.boot:spring-boot-starter-actuator'
                    implementation 'io.micrometer:micrometer-registry-otlp'
                }
                """
            )
          )
        );
    }

    @Test
    void reactorGetsMicrometerVersionOnItsRoot() {
        rewriteRun(
          //language=xml
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-starter-parent</artifactId>
                      <version>2.5.5</version>
                  </parent>
                  <groupId>com.example</groupId>
                  <artifactId>shop</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
                  <modules>
                      <module>app</module>
                      <module>web</module>
                  </modules>
              </project>
              """,
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-starter-parent</artifactId>
                      <version>2.5.5</version>
                  </parent>
                  <groupId>com.example</groupId>
                  <artifactId>shop</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
                  <modules>
                      <module>app</module>
                      <module>web</module>
                  </modules>
                  <properties>
                      <micrometer.version>1.12.13</micrometer.version>
                  </properties>
              </project>
              """
          ),
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>com.example</groupId>
                        <artifactId>shop</artifactId>
                        <version>1.0.0</version>
                    </parent>
                    <artifactId>app</artifactId>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>com.newrelic.telemetry</groupId>
                            <artifactId>micrometer-registry-new-relic</artifactId>
                            <version>0.10.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """,
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>com.example</groupId>
                        <artifactId>shop</artifactId>
                        <version>1.0.0</version>
                    </parent>
                    <artifactId>app</artifactId>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-otlp</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          ),
          mavenProject("web",
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>com.example</groupId>
                        <artifactId>shop</artifactId>
                        <version>1.0.0</version>
                    </parent>
                    <artifactId>web</artifactId>
                    <dependencies>
                        <dependency>
                            <groupId>com.example</groupId>
                            <artifactId>app</artifactId>
                            <version>1.0.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void parentManagingTheRegistryGetsNoMicrometerVersion() {
        rewriteRun(
          //language=xml
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-starter-parent</artifactId>
                      <version>3.1.2</version>
                  </parent>
                  <groupId>com.example</groupId>
                  <artifactId>shop</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
                  <modules>
                      <module>app</module>
                  </modules>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.newrelic.telemetry</groupId>
                              <artifactId>micrometer-registry-new-relic</artifactId>
                              <version>0.10.0</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """,
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-starter-parent</artifactId>
                      <version>3.1.2</version>
                  </parent>
                  <groupId>com.example</groupId>
                  <artifactId>shop</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
                  <modules>
                      <module>app</module>
                  </modules>
              </project>
              """
          ),
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>com.example</groupId>
                        <artifactId>shop</artifactId>
                        <version>1.0.0</version>
                    </parent>
                    <artifactId>app</artifactId>
                    <dependencies>
                        <dependency>
                            <groupId>com.newrelic.telemetry</groupId>
                            <artifactId>micrometer-registry-new-relic</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """,
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>com.example</groupId>
                        <artifactId>shop</artifactId>
                        <version>1.0.0</version>
                    </parent>
                    <artifactId>app</artifactId>
                    <dependencies>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-otlp</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void springBootBomImportWithoutParentIsLeftAlone() {
        rewriteRun(
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE,
              """
                /*~~(Not migrated to the OTLP registry: `app/pom.xml` resolves Micrometer 1.7.4, and has neither a `micrometer.version` property nor a `micrometer-core` dependency to raise it to 1.12.13 with)~~>*/import com.newrelic.telemetry.micrometer.NewRelicRegistry;
                /*~~(Not migrated to the OTLP registry: `app/pom.xml` resolves Micrometer 1.7.4, and has neither a `micrometer.version` property nor a `micrometer-core` dependency to raise it to 1.12.13 with)~~>*/import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

                class Metrics {
                    NewRelicRegistry registry(NewRelicRegistryConfig config) {
                        return NewRelicRegistry.builder(config).build();
                    }
                }
                """
            )),
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <dependencyManagement>
                        <dependencies>
                            <dependency>
                                <groupId>org.springframework.boot</groupId>
                                <artifactId>spring-boot-dependencies</artifactId>
                                <version>2.5.5</version>
                                <type>pom</type>
                                <scope>import</scope>
                            </dependency>
                        </dependencies>
                    </dependencyManagement>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>com.newrelic.telemetry</groupId>
                            <artifactId>micrometer-registry-new-relic</artifactId>
                            <version>0.10.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void versionCatalogLeavesTheRepositoryAlone() {
        rewriteRun(
          text(
            """
              [libraries]
              newrelic-micrometer = { module = "com.newrelic.telemetry:micrometer-registry-new-relic", version = "0.10.0" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          ),
          //language=groovy
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              dependencies {
                  implementation libs.newrelic.micrometer
              }
              """
          ),
          srcMainJava(java(REGISTRY_BEFORE,
            """
              /*~~(Not migrated to the OTLP registry: `gradle/libs.versions.toml` declares the registry in a version catalog)~~>*/import com.newrelic.telemetry.micrometer.NewRelicRegistry;
              /*~~(Not migrated to the OTLP registry: `gradle/libs.versions.toml` declares the registry in a version catalog)~~>*/import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              class Metrics {
                  NewRelicRegistry registry(NewRelicRegistryConfig config) {
                      return NewRelicRegistry.builder(config).build();
                  }
              }
              """
          ))
        );
    }

    @Test
    void gradleDeclarationsInAnyNotation() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=groovy
            buildGradle(
              """
                plugins {
                    id 'java'
                }

                repositories {
                    mavenCentral()
                }

                ext {
                    newRelicVersion = '0.10.0'
                }

                dependencies {
                    implementation(
                        'org.slf4j:slf4j-api:2.0.16',
                        'com.newrelic.telemetry:micrometer-registry-new-relic:0.10.0'
                    )
                    testImplementation "com.newrelic.telemetry:micrometer-registry-new-relic:${newRelicVersion}"
                }
                """,
              """
                plugins {
                    id 'java'
                }

                repositories {
                    mavenCentral()
                }

                ext {
                    newRelicVersion = '0.10.0'
                }

                dependencies {
                    implementation(
                        'org.slf4j:slf4j-api:2.0.16',
                        'io.micrometer:micrometer-registry-otlp:1.12.13'
                    )
                    testImplementation "io.micrometer:micrometer-registry-otlp:1.12.13"
                }
                """
            )
          )
        );
    }

    @Test
    void rootBuildDeclaringTheRegistryForSubprojects() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          //language=groovy
          settingsGradle(
            """
              rootProject.name = 'shop'
              include 'app'
              """
          ),
          //language=groovy
          buildGradle(
            """
              plugins {
                  id 'io.spring.dependency-management' version '1.1.7' apply false
              }

              subprojects {
                  apply plugin: 'java'
                  apply plugin: 'io.spring.dependency-management'

                  repositories {
                      mavenCentral()
                  }

                  dependencyManagement {
                      imports {
                          mavenBom 'org.springframework.boot:spring-boot-dependencies:2.6.7'
                      }
                  }

                  dependencies {
                      implementation 'org.springframework.boot:spring-boot-starter-actuator'
                      implementation 'com.newrelic.telemetry:micrometer-registry-new-relic:0.10.0'
                  }
              }
              """,
            """
              plugins {
                  id 'io.spring.dependency-management' version '1.1.7' apply false
              }

              subprojects {
                  apply plugin: 'java'
                  apply plugin: 'io.spring.dependency-management'

                  repositories {
                      mavenCentral()
                  }

                  dependencyManagement {
                      imports {
                          mavenBom 'org.springframework.boot:spring-boot-dependencies:2.6.7'
                      }
                  }

                  dependencies {
                      implementation 'org.springframework.boot:spring-boot-starter-actuator'
                      implementation 'io.micrometer:micrometer-registry-otlp:1.12.13'
                  }
              }
              """
          ),
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=groovy
            buildGradle(
              """
                description = 'The shop'
                """
            )
          ),
          properties(
            null,
            "micrometer.version=1.12.13",
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @Test
    void registryFromOutsideTheRepositoryLeavesItAlone() {
        rewriteRun(
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE,
              """
                /*~~(Not migrated to the OTLP registry: `app/pom.xml` gets the registry through `io.micronaut.micrometer:micronaut-micrometer-registry-new-relic-telemetry`, from outside the repository)~~>*/import com.newrelic.telemetry.micrometer.NewRelicRegistry;
                /*~~(Not migrated to the OTLP registry: `app/pom.xml` gets the registry through `io.micronaut.micrometer:micronaut-micrometer-registry-new-relic-telemetry`, from outside the repository)~~>*/import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

                class Metrics {
                    NewRelicRegistry registry(NewRelicRegistryConfig config) {
                        return NewRelicRegistry.builder(config).build();
                    }
                }
                """
            )),
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <dependencies>
                        <dependency>
                            <groupId>io.micronaut.micrometer</groupId>
                            <artifactId>micronaut-micrometer-registry-new-relic-telemetry</artifactId>
                            <version>4.5.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    //language=xml
    private static final String PLAIN_POM_BEFORE = """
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

    @Test
    void unreadableBuildOfAnotherModuleDoesNotStopTheMigration() {
        rewriteRun(
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=xml
            pomXml(
              PLAIN_POM_BEFORE,
              """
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
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-otlp</artifactId>
                            <version>1.14.5</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          ),
          text(
            "<project><parent><artifactId>unpublished</artifactId></parent></project>",
            spec -> spec.path("examples/other/pom.xml")
          )
        );
    }

    @Test
    void unreadableBuildOfTheCodeLeavesTheRepositoryAlone() {
        rewriteRun(
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE,
              """
                /*~~(Not migrated to the OTLP registry: `app/pom.xml`, which builds `app/src/main/java/Metrics.java`, couldn't be read as a Maven or Gradle build)~~>*/import com.newrelic.telemetry.micrometer.NewRelicRegistry;
                /*~~(Not migrated to the OTLP registry: `app/pom.xml`, which builds `app/src/main/java/Metrics.java`, couldn't be read as a Maven or Gradle build)~~>*/import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

                class Metrics {
                    NewRelicRegistry registry(NewRelicRegistryConfig config) {
                        return NewRelicRegistry.builder(config).build();
                    }
                }
                """
            )),
            text(
              "<project><parent><artifactId>unpublished</artifactId></parent></project>",
              spec -> spec.path("pom.xml")
            )
          ),
          mavenProject("lib",
            //language=xml
            pomXml(PLAIN_POM_BEFORE.replace("<artifactId>app</artifactId>", "<artifactId>lib</artifactId>"))
          )
        );
    }

    @Test
    void gradleProjectGettingTheRegistryFromOutsideLeavesTheRepositoryAlone() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          //language=groovy
          settingsGradle(
            """
              rootProject.name = 'shop'
              include 'a', 'b'
              """
          ),
          mavenProject("a",
            srcMainJava(java(REGISTRY_BEFORE,
              """
              /*~~(Not migrated to the OTLP registry: `b/build.gradle` gets the registry through `io.micronaut.micrometer:micronaut-micrometer-registry-new-relic-telemetry`, from outside the repository)~~>*/import com.newrelic.telemetry.micrometer.NewRelicRegistry;
              /*~~(Not migrated to the OTLP registry: `b/build.gradle` gets the registry through `io.micronaut.micrometer:micronaut-micrometer-registry-new-relic-telemetry`, from outside the repository)~~>*/import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              class Metrics {
                  NewRelicRegistry registry(NewRelicRegistryConfig config) {
                      return NewRelicRegistry.builder(config).build();
                  }
              }
              """
            )),
            //language=groovy
            buildGradle(
              """
                plugins {
                    id 'java'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation 'com.newrelic.telemetry:micrometer-registry-new-relic:0.10.0'
                }
                """
            )
          ),
          mavenProject("b",
            //language=groovy
            buildGradle(
              """
                plugins {
                    id 'java'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation 'io.micronaut.micrometer:micronaut-micrometer-registry-new-relic-telemetry:4.5.0'
                }
                """
            )
          )
        );
    }

    @Test
    void unparsedSourceUsingTheRegistryLeavesTheRepositoryAlone() {
        rewriteRun(
          mavenProject("app",
            srcMainJava(
              java(REGISTRY_BEFORE,
                """
                /*~~(Not migrated to the OTLP registry: `app/src/main/java/Other.java` refers to the registry but couldn't be parsed)~~>*/import com.newrelic.telemetry.micrometer.NewRelicRegistry;
                /*~~(Not migrated to the OTLP registry: `app/src/main/java/Other.java` refers to the registry but couldn't be parsed)~~>*/import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

                class Metrics {
                    NewRelicRegistry registry(NewRelicRegistryConfig config) {
                        return NewRelicRegistry.builder(config).build();
                    }
                }
                """
              ),
              text(
                """
                  import com.newrelic.telemetry.micrometer.NewRelicRegistry;

                  class Other {
                      NewRelicRegistry registry;
                  }
                  """,
                spec -> spec.path("Other.java")
              )
            ),
            //language=xml
            pomXml(PLAIN_POM_BEFORE)
          )
        );
    }

    @Test
    void repositoryWithoutMavenOrGradleBuildIsLeftAlone() {
        rewriteRun(
          text(
            "java_library(name = 'metrics', deps = ['@maven//:com_newrelic_telemetry_micrometer_registry_new_relic'])",
            spec -> spec.path("BUILD.bazel")
          ),
          java(REGISTRY_BEFORE,
            """
            /*~~(Not migrated to the OTLP registry: the repository has no Maven or Gradle build whose dependencies the migration can change)~~>*/import com.newrelic.telemetry.micrometer.NewRelicRegistry;
            /*~~(Not migrated to the OTLP registry: the repository has no Maven or Gradle build whose dependencies the migration can change)~~>*/import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

            class Metrics {
                NewRelicRegistry registry(NewRelicRegistryConfig config) {
                    return NewRelicRegistry.builder(config).build();
                }
            }
            """
          )
        );
    }

    @Test
    void registryManagedOutsideTheRepositoryGetsAVersion() {
        rewriteRun(
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <dependencyManagement>
                        <dependencies>
                            <dependency>
                                <groupId>io.micronaut.micrometer</groupId>
                                <artifactId>micronaut-micrometer-bom</artifactId>
                                <version>4.5.0</version>
                                <type>pom</type>
                                <scope>import</scope>
                            </dependency>
                        </dependencies>
                    </dependencyManagement>
                    <dependencies>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-core</artifactId>
                            <version>1.14.5</version>
                        </dependency>
                        <dependency>
                            <groupId>com.newrelic.telemetry</groupId>
                            <artifactId>micrometer-registry-new-relic</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """,
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <dependencyManagement>
                        <dependencies>
                            <dependency>
                                <groupId>io.micronaut.micrometer</groupId>
                                <artifactId>micronaut-micrometer-bom</artifactId>
                                <version>4.5.0</version>
                                <type>pom</type>
                                <scope>import</scope>
                            </dependency>
                        </dependencies>
                    </dependencyManagement>
                    <dependencies>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-core</artifactId>
                            <version>1.14.5</version>
                        </dependency>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-otlp</artifactId>
                            <version>1.14.5</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void existingMicrometerVersionInGradlePropertiesIsRaised() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=groovy
            buildGradle(
              """
                plugins {
                    id 'java'
                    id 'io.spring.dependency-management' version '1.1.7'
                }

                repositories {
                    mavenCentral()
                }

                dependencyManagement {
                    imports {
                        mavenBom 'org.springframework.boot:spring-boot-dependencies:2.6.7'
                    }
                }

                dependencies {
                    implementation 'org.springframework.boot:spring-boot-starter-actuator'
                    implementation 'com.newrelic.telemetry:micrometer-registry-new-relic:0.10.0'
                }
                """,
              """
                plugins {
                    id 'java'
                    id 'io.spring.dependency-management' version '1.1.7'
                }

                repositories {
                    mavenCentral()
                }

                dependencyManagement {
                    imports {
                        mavenBom 'org.springframework.boot:spring-boot-dependencies:2.6.7'
                    }
                }

                dependencies {
                    implementation 'org.springframework.boot:spring-boot-starter-actuator'
                    implementation 'io.micrometer:micrometer-registry-otlp:1.12.13'
                }
                """
            ),
            properties(
              """
                org.gradle.jvmargs=-Xmx1g
                micrometer.version=1.9.0
                """,
              """
                org.gradle.jvmargs=-Xmx1g
                micrometer.version=1.12.13
                """,
              spec -> spec.path("gradle.properties")
            )
          )
        );
    }

    @Test
    void subprojectsWithoutBuildFilesLeaveTheRepositoryAlone() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          //language=groovy
          settingsGradle(
            """
              rootProject.name = 'shop'
              include 'app'
              // The test writes only build files, so the directory of a project without one doesn't exist yet
              new File(rootDir, 'app').mkdirs()
              """
          ),
          //language=groovy
          buildGradle(
            """
              subprojects {
                  apply plugin: 'java'

                  repositories {
                      mavenCentral()
                  }

                  dependencies {
                      implementation 'com.newrelic.telemetry:micrometer-registry-new-relic:0.10.0'
                  }
              }
              """
          ),
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE,
              """
              /*~~(Not migrated to the OTLP registry: `build.gradle` declares the registry for projects whose Micrometer the migration can't see, such as ones without a build file of their own)~~>*/import com.newrelic.telemetry.micrometer.NewRelicRegistry;
              /*~~(Not migrated to the OTLP registry: `build.gradle` declares the registry for projects whose Micrometer the migration can't see, such as ones without a build file of their own)~~>*/import com.newrelic.telemetry.micrometer.NewRelicRegistryConfig;

              class Metrics {
                  NewRelicRegistry registry(NewRelicRegistryConfig config) {
                      return NewRelicRegistry.builder(config).build();
                  }
              }
              """
            ))
          )
        );
    }

    @Test
    void mavenModuleUsingALibraryWithTheRegistryGetsNewerMicrometer() {
        rewriteRun(
          //language=xml
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>shop</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
                  <modules>
                      <module>lib</module>
                      <module>app</module>
                  </modules>
              </project>
              """
          ),
          mavenProject("lib",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>lib</artifactId>
                    <version>1.0.0</version>
                    <dependencies>
                        <dependency>
                            <groupId>com.newrelic.telemetry</groupId>
                            <artifactId>micrometer-registry-new-relic</artifactId>
                            <version>0.10.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """,
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>lib</artifactId>
                    <version>1.0.0</version>
                    <dependencies>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-otlp</artifactId>
                            <version>1.12.13</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          ),
          mavenProject("app",
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>2.5.5</version>
                        <relativePath/>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>com.example</groupId>
                            <artifactId>lib</artifactId>
                            <version>1.0.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """,
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>2.5.5</version>
                        <relativePath/>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <properties>
                        <micrometer.version>1.12.13</micrometer.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>com.example</groupId>
                            <artifactId>lib</artifactId>
                            <version>1.0.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void gradleProjectUsingALibraryWithTheRegistryGetsNewerMicrometer() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          //language=groovy
          settingsGradle(
            """
              rootProject.name = 'shop'
              include 'lib', 'app'
              """
          ),
          mavenProject("lib",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=groovy
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    api 'com.newrelic.telemetry:micrometer-registry-new-relic:0.10.0'
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    api 'io.micrometer:micrometer-registry-otlp:1.12.13'
                }
                """
            )
          ),
          mavenProject("app",
            //language=groovy
            buildGradle(
              """
                plugins {
                    id 'java'
                    id 'io.spring.dependency-management' version '1.1.7'
                }

                repositories {
                    mavenCentral()
                }

                dependencyManagement {
                    imports {
                        mavenBom 'org.springframework.boot:spring-boot-dependencies:2.6.7'
                    }
                }

                dependencies {
                    implementation 'org.springframework.boot:spring-boot-starter-actuator'
                    implementation project(':lib')
                }
                """
            )
          ),
          properties(
            null,
            "micrometer.version=1.12.13",
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @Test
    void scalaSourceUsingTheRegistryLeavesTheRepositoryAlone() {
        rewriteRun(
          mavenProject("app",
            text(
              """
                package com.example

                import com.newrelic.telemetry.micrometer.{NewRelicRegistry, NewRelicRegistryConfig}

                object Metrics {
                  def registry(config: NewRelicRegistryConfig): NewRelicRegistry =
                    NewRelicRegistry.builder(config).build()
                }
                """,
              spec -> spec.path("src/main/scala/com/example/Metrics.scala")
            ),
            //language=xml
            pomXml(PLAIN_POM_BEFORE)
          )
        );
    }

    @Test
    void moduleWhoseNearerMicrometerStaysOldIsLeftAlone() {
        rewriteRun(
          //language=xml
          pomXml(
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>shop</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
                  <modules>
                      <module>lib</module>
                      <module>app</module>
                  </modules>
              </project>
              """
          ),
          mavenProject("lib",
            srcMainJava(java(REGISTRY_BEFORE, spec -> spec.after(actual -> {
                org.assertj.core.api.Assertions.assertThat(actual)
                  .as("app keeps micrometer-core 1.9.0 from micrometer-registry-prometheus, nearer than the OTLP registry's")
                  .contains("Not migrated to the OTLP registry: ");
                return actual;
            }))),
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>lib</artifactId>
                    <version>1.0.0</version>
                    <dependencies>
                        <dependency>
                            <groupId>com.newrelic.telemetry</groupId>
                            <artifactId>micrometer-registry-new-relic</artifactId>
                            <version>0.10.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          ),
          mavenProject("app",
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <dependencies>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-prometheus</artifactId>
                            <version>1.9.0</version>
                        </dependency>
                        <dependency>
                            <groupId>com.example</groupId>
                            <artifactId>lib</artifactId>
                            <version>1.0.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void enforcedPlatformPinningMicrometerLeavesTheRepositoryAlone() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, spec -> spec.after(actual -> {
                org.assertj.core.api.Assertions.assertThat(actual)
                  .as("the enforced Spring Boot 2.7 platform keeps micrometer-registry-otlp at 1.9, whose OtlpConfig has no headers()")
                  .contains("Not migrated to the OTLP registry: ");
                return actual;
            }))),
            //language=groovy
            buildGradle(
              """
                plugins {
                    id 'java'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation enforcedPlatform('org.springframework.boot:spring-boot-dependencies:2.7.18')
                    implementation 'org.springframework.boot:spring-boot-starter-actuator'
                    implementation 'com.newrelic.telemetry:micrometer-registry-new-relic:0.10.0'
                }
                """
            )
          )
        );
    }

    @Test
    void micrometerVersionSetInTheBuildScriptIsRaised() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=groovy
            buildGradle(
              """
                plugins {
                    id 'java'
                    id 'io.spring.dependency-management' version '1.1.7'
                }

                repositories {
                    mavenCentral()
                }

                ext['micrometer.version'] = '1.10.13'

                dependencyManagement {
                    imports {
                        mavenBom 'org.springframework.boot:spring-boot-dependencies:2.7.18'
                    }
                }

                dependencies {
                    implementation 'org.springframework.boot:spring-boot-starter-actuator'
                    implementation 'com.newrelic.telemetry:micrometer-registry-new-relic:0.10.0'
                }
                """,
              """
                plugins {
                    id 'java'
                    id 'io.spring.dependency-management' version '1.1.7'
                }

                repositories {
                    mavenCentral()
                }

                ext['micrometer.version'] = '1.12.13'

                dependencyManagement {
                    imports {
                        mavenBom 'org.springframework.boot:spring-boot-dependencies:2.7.18'
                    }
                }

                dependencies {
                    implementation 'org.springframework.boot:spring-boot-starter-actuator'
                    implementation 'io.micrometer:micrometer-registry-otlp:1.12.13'
                }
                """
            )
          )
        );
    }

    @Test
    void explicitMicrometerCoreVersionUnderSpringBoot2IsRaisedToo() {
        rewriteRun(
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>2.5.5</version>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-core</artifactId>
                            <version>1.7.12</version>
                        </dependency>
                        <dependency>
                            <groupId>com.newrelic.telemetry</groupId>
                            <artifactId>micrometer-registry-new-relic</artifactId>
                            <version>0.10.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """,
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>2.5.5</version>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <properties>
                        <micrometer.version>1.12.13</micrometer.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-core</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-otlp</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void springBoot25PrometheusRegistryGetsThePrometheusClientMicrometer112Needs() {
        rewriteRun(
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>2.5.5</version>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-prometheus</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>com.newrelic.telemetry</groupId>
                            <artifactId>micrometer-registry-new-relic</artifactId>
                            <version>0.10.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """,
              // Spring Boot 2.5 manages simpleclient 0.10.0, which lacks the exemplars the Prometheus registry of
              // Micrometer 1.12 uses
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>2.5.5</version>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <properties>
                        <micrometer.version>1.12.13</micrometer.version>
                        <prometheus-pushgateway.version>0.16.0</prometheus-pushgateway.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-prometheus</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-otlp</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void micrometerArtifactInAVersionOfItsOwnIsRaisedToo() {
        rewriteRun(
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>2.5.5</version>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-prometheus</artifactId>
                            <version>1.8.3</version>
                        </dependency>
                        <dependency>
                            <groupId>com.newrelic.telemetry</groupId>
                            <artifactId>micrometer-registry-new-relic</artifactId>
                            <version>0.10.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """,
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>2.5.5</version>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <properties>
                        <micrometer.version>1.12.13</micrometer.version>
                        <prometheus-pushgateway.version>0.16.0</prometheus-pushgateway.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-prometheus</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-otlp</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void micrometerArtifactManagedInAVersionOfItsOwnLeavesTheRepositoryAlone() {
        rewriteRun(
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, spec -> spec.after(actual -> {
                assertThat(actual).contains(
                  "Not migrated to the OTLP registry: `app/pom.xml` resolves io.micrometer:micrometer-registry-prometheus 1.9.0, " +
                  "which would stay behind Micrometer 1.12.13");
                return actual;
            }))),
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <dependencyManagement>
                        <dependencies>
                            <dependency>
                                <groupId>io.micrometer</groupId>
                                <artifactId>micrometer-registry-prometheus</artifactId>
                                <version>1.9.0</version>
                            </dependency>
                        </dependencies>
                    </dependencyManagement>
                    <dependencies>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-core</artifactId>
                            <version>1.9.0</version>
                        </dependency>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-prometheus</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>com.newrelic.telemetry</groupId>
                            <artifactId>micrometer-registry-new-relic</artifactId>
                            <version>0.10.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void unreadScalaSourceLeavesTheRepositoryAlone() {
        rewriteRun(
          mavenProject("app",
            other("object Metrics", spec -> spec.path("src/main/scala/com/example/Metrics.scala")),
            //language=xml
            pomXml(PLAIN_POM_BEFORE)
          )
        );
    }

    @Test
    void kotlinSourceUsingTheRegistryThroughAStarImportLeavesTheRepositoryAlone() {
        rewriteRun(
          spec -> spec.parser(KotlinParser.builder()
            .classpathFromResources(new InMemoryExecutionContext(),
              "micrometer-registry-new-relic-0.10", "telemetry-core", "micrometer-core-1.11",
              "micrometer-commons-1.11", "micrometer-observation-1.11")),
          mavenProject("app",
            srcMainKotlin(
              //language=kotlin
              kotlin(
                """
                  import com.newrelic.telemetry.micrometer.*

                  fun registry(config: NewRelicRegistryConfig): NewRelicRegistry = NewRelicRegistry.builder(config).build()
                  """,
                spec -> spec.after(actual -> {
                    assertThat(actual).contains("Not migrated to the OTLP registry: the migration rewrites Java sources only");
                    return actual;
                })
              )
            ),
            //language=xml
            pomXml(
              """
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
                """
            )
          )
        );
    }

    @Test
    void springBoot23PrometheusClientFollowsMicrometer() {
        rewriteRun(
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=xml
            pomXml(
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>2.3.4.RELEASE</version>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-prometheus</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>com.newrelic.telemetry</groupId>
                            <artifactId>micrometer-registry-new-relic</artifactId>
                            <version>0.6.0</version>
                        </dependency>
                    </dependencies>
                </project>
                """,
              // Spring Boot 2.3 doesn't manage simpleclient, so the Prometheus registry brings the one it needs
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>2.3.4.RELEASE</version>
                    </parent>
                    <groupId>com.example</groupId>
                    <artifactId>app</artifactId>
                    <version>1.0.0</version>
                    <properties>
                        <micrometer.version>1.12.13</micrometer.version>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-actuator</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-prometheus</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.micrometer</groupId>
                            <artifactId>micrometer-registry-otlp</artifactId>
                        </dependency>
                    </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void gradleSpringBoot23PrometheusClientFollowsMicrometer() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=groovy
            buildGradle(
              """
                plugins {
                    id 'java'
                    id 'io.spring.dependency-management' version '1.1.7'
                }

                repositories {
                    mavenCentral()
                }

                dependencyManagement {
                    imports {
                        mavenBom 'org.springframework.boot:spring-boot-dependencies:2.3.12.RELEASE'
                    }
                }

                dependencies {
                    implementation 'org.springframework.boot:spring-boot-starter-actuator'
                    implementation 'io.micrometer:micrometer-registry-prometheus'
                    implementation 'com.newrelic.telemetry:micrometer-registry-new-relic:0.10.0'
                }
                """,
              """
                plugins {
                    id 'java'
                    id 'io.spring.dependency-management' version '1.1.7'
                }

                repositories {
                    mavenCentral()
                }

                dependencyManagement {
                    imports {
                        mavenBom 'org.springframework.boot:spring-boot-dependencies:2.3.12.RELEASE'
                    }
                }

                dependencies {
                    implementation 'org.springframework.boot:spring-boot-starter-actuator'
                    implementation 'io.micrometer:micrometer-registry-prometheus'
                    implementation 'io.micrometer:micrometer-registry-otlp:1.12.13'
                }
                """
            ),
            properties(
              null,
              """
                micrometer.version=1.12.13
                """,
              spec -> spec.path("gradle.properties")
            )
          )
        );
    }

    @Test
    void gradleSpringBoot25PrometheusRegistryGetsThePrometheusClientMicrometer112Needs() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=groovy
            buildGradle(
              """
                plugins {
                    id 'java'
                    id 'io.spring.dependency-management' version '1.1.7'
                }

                repositories {
                    mavenCentral()
                }

                dependencyManagement {
                    imports {
                        mavenBom 'org.springframework.boot:spring-boot-dependencies:2.5.15'
                    }
                }

                dependencies {
                    implementation 'org.springframework.boot:spring-boot-starter-actuator'
                    implementation 'io.micrometer:micrometer-registry-prometheus'
                    implementation 'com.newrelic.telemetry:micrometer-registry-new-relic:0.10.0'
                }
                """,
              """
                plugins {
                    id 'java'
                    id 'io.spring.dependency-management' version '1.1.7'
                }

                repositories {
                    mavenCentral()
                }

                dependencyManagement {
                    imports {
                        mavenBom 'org.springframework.boot:spring-boot-dependencies:2.5.15'
                    }
                }

                dependencies {
                    implementation 'org.springframework.boot:spring-boot-starter-actuator'
                    implementation 'io.micrometer:micrometer-registry-prometheus'
                    implementation 'io.micrometer:micrometer-registry-otlp:1.12.13'
                }
                """
            ),
            properties(
              null,
              """
                micrometer.version=1.12.13
                prometheus-pushgateway.version=0.16.0
                """,
              spec -> spec.path("gradle.properties")
            )
          )
        );
    }

    @Test
    void kotlinBuildSettingMicrometerVersionGetsItRaised() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          mavenProject("app",
            srcMainJava(java(REGISTRY_BEFORE, REGISTRY_AFTER)),
            //language=kotlin
            buildGradleKts(
              """
                plugins {
                    java
                    id("io.spring.dependency-management") version "1.1.7"
                }

                repositories {
                    mavenCentral()
                }

                extra["micrometer.version"] = "1.10.13"

                dependencyManagement {
                    imports {
                        mavenBom("org.springframework.boot:spring-boot-dependencies:2.7.18")
                    }
                }

                dependencies {
                    implementation("org.springframework.boot:spring-boot-starter-actuator")
                    implementation("com.newrelic.telemetry:micrometer-registry-new-relic:0.10.0")
                }
                """,
              """
                plugins {
                    java
                    id("io.spring.dependency-management") version "1.1.7"
                }

                repositories {
                    mavenCentral()
                }

                extra["micrometer.version"] = "1.12.13"

                dependencyManagement {
                    imports {
                        mavenBom("org.springframework.boot:spring-boot-dependencies:2.7.18")
                    }
                }

                dependencies {
                    implementation("org.springframework.boot:spring-boot-starter-actuator")
                    implementation("io.micrometer:micrometer-registry-otlp:1.12.13")
                }
                """
            )
          )
        );
    }
}
