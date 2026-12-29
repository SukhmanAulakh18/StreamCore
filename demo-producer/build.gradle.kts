plugins {
    application
    alias(libs.plugins.cyclonedx)
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

repositories { mavenCentral() }

dependencies {
    implementation(libs.kafka.clients)
    constraints {
        implementation(libs.lz4.java)
        implementation(libs.snappy.java)
    }

    testImplementation(platform(libs.junit.bom))
    testImplementation(platform(libs.testcontainers.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj)
    testImplementation(libs.testcontainers.kafka)
    testImplementation(libs.testcontainers.junit)
    testRuntimeOnly(libs.junit.launcher)
}

application {
    mainClass = "io.github.sukhmanaulakh18.streamcore.demo.DemoMain"
}

tasks.withType<JavaCompile> {
    options.compilerArgs.addAll(listOf("-Xlint:all,-serial", "-Werror"))
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Downloads every external dependency without compiling anything, so the Docker build can cache them in a layer
// of their own and then build offline (see the Dockerfile). Project dependencies are skipped: they are built from source.
tasks.register("resolveDependencies") {
    val external = listOf(configurations.compileClasspath, configurations.runtimeClasspath).map { cfg ->
        cfg.get().incoming.artifactView { componentFilter { it is org.gradle.api.artifacts.component.ModuleComponentIdentifier } }.files
    }
    doLast { external.forEach { it.files } }
}

// SBOM of what the image ships (./gradlew :demo-producer:cyclonedxDirectBom, run by the release workflow).
tasks.cyclonedxDirectBom {
    includeConfigs.set(listOf("runtimeClasspath"))
}
