plugins {
    id("org.openrewrite.build.recipe-library") version "latest.release"
    id("org.openrewrite.build.moderne-source-available-license") version "latest.release"
}

group = "org.openrewrite.recipe"
description = "Micrometer Migration"

recipeDependencies {
    parserClasspath("io.dropwizard.metrics:metrics-core:4.2.23")
    parserClasspath("io.micrometer:micrometer-commons:1.11.3")
    parserClasspath("io.micrometer:micrometer-core:1.11.3")
    parserClasspath("io.micrometer:micrometer-observation:1.11.3")
    parserClasspath("com.squareup.misk:misk-metrics:2023.09.27.194750-c3aa143")
    parserClasspath("org.jetbrains.kotlin:kotlin-stdlib:1.9.0")

    testParserClasspath("io.prometheus:simpleclient:0.16.0")
}

val rewriteVersion = rewriteRecipe.rewriteVersion.get()
dependencies {
    implementation(platform("org.openrewrite:rewrite-bom:$rewriteVersion"))
    implementation("org.openrewrite:rewrite-java")
    implementation("org.openrewrite:rewrite-kotlin")
    implementation("org.openrewrite.recipe:rewrite-java-dependencies:$rewriteVersion")

    annotationProcessor("org.openrewrite:rewrite-templating:$rewriteVersion")
    implementation("org.openrewrite:rewrite-templating:$rewriteVersion")
    compileOnly("com.google.errorprone:error_prone_core:2.+") {
        exclude("com.google.auto.service", "auto-service-annotations")
        exclude("io.github.eisop","dataflow-errorprone")
    }

    compileOnly("io.micrometer:micrometer-core:latest.release")
    compileOnly("io.prometheus:simpleclient:latest.release")

    testImplementation("org.openrewrite:rewrite-java-21")
    testImplementation("org.openrewrite:rewrite-test")
    testImplementation("org.openrewrite:rewrite-gradle")
    testImplementation("org.openrewrite:rewrite-maven")

    testImplementation("org.openrewrite:rewrite-test")

    testImplementation("io.micrometer:micrometer-registry-prometheus-simpleclient:latest.release")
    testImplementation("com.google.guava:guava:latest.release")
}

tasks.withType<Test>().configureEach {
    // Fails a test whose recipe gives the code it writes other types than a parser gives that code
    systemProperty("org.openrewrite.test.parserTypedTrees", true)
}
