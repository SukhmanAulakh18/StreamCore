plugins {
    application
    `java-library`
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

repositories { mavenCentral() }

dependencies {
    api(project(":lab-sample"))
    implementation(libs.kafka.clients)
    // Jackson comes from the Spring Boot BOM so the control plane can embed this library without a version clash.
    implementation(platform(libs.spring.boot.bom))
    implementation(libs.jackson.databind)
    runtimeOnly(libs.postgresql)

    testImplementation(platform(libs.junit.bom))
    testImplementation(platform(libs.testcontainers.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj)
    testImplementation(libs.testcontainers.kafka)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.postgresql)
    testRuntimeOnly(libs.junit.launcher)
}

application {
    mainClass = "io.github.sukhmanaulakh18.streamcore.lab.cli.LabCli"
    applicationName = "streamcore-lab"
}

tasks.withType<JavaCompile> {
    options.compilerArgs.addAll(listOf("-Xlint:all,-serial", "-Werror"))
}

tasks.test {
    useJUnitPlatform()
    systemProperty("openapi.path", rootProject.file("docs/api/openapi.yaml").absolutePath)
    // The Toxiproxy image used by the gate. Override with LAB_TOXIPROXY_IMAGE (for example a locally built image).
    systemProperty("lab.toxiproxy.image", System.getenv("LAB_TOXIPROXY_IMAGE") ?: "ghcr.io/shopify/toxiproxy:2.12.0")
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Fetches every external dependency, for the control plane image's dependency layer (control-plane/Dockerfile).
tasks.register("resolveDependencies") {
    val external = listOf(configurations.compileClasspath, configurations.runtimeClasspath).map { cfg ->
        cfg.get().incoming.artifactView { componentFilter { it is org.gradle.api.artifacts.component.ModuleComponentIdentifier } }.files
    }
    doLast { external.forEach { it.files } }
}
