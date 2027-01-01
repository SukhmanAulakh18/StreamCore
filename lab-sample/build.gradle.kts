plugins {
    `java-library`
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

repositories { mavenCentral() }

dependencies {
    api(libs.kafka.clients)
    // Also reaches lab and control-plane, which depend on this project.
    constraints {
        api(libs.lz4.java)
        api(libs.snappy.java)
    }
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
    testRuntimeOnly(libs.junit.launcher)
}

tasks.withType<JavaCompile> {
    options.compilerArgs.addAll(listOf("-Xlint:all,-serial", "-Werror"))
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Fetches every external dependency, for the control plane image's dependency layer (control-plane/Dockerfile).
tasks.register("resolveDependencies") {
    val external = listOf(configurations.compileClasspath, configurations.runtimeClasspath).map { cfg ->
        cfg.get().incoming.artifactView { componentFilter { it is org.gradle.api.artifacts.component.ModuleComponentIdentifier } }.files
    }
    doLast { external.forEach { it.files } }
}
