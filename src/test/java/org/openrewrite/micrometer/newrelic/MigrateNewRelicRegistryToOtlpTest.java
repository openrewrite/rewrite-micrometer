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

import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.settingsGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.java.Assertions.mavenProject;
import static org.openrewrite.java.Assertions.srcMainJava;
import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.maven.Assertions.pomXml;
import static org.openrewrite.properties.Assertions.properties;
import static org.openrewrite.test.SourceSpecs.text;

class MigrateNewRelicRegistryToOtlpTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipeFromResources("org.openrewrite.micrometer.newrelic.MigrateNewRelicRegistryToOtlp")
          .parser(JavaParser.fromJavaVersion()
            .classpathFromResources(new InMemoryExecutionContext(),
              "micrometer-registry-new-relic-0.10", "telemetry-core", "micrometer-core-1.11",
              "micrometer-commons-1.11", "micrometer-observation-1.11", "micrometer-registry-otlp-1.11"));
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

    @DocumentExample
    @Test
    void springBoot3ManagesTheOtlpRegistry() {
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
}
