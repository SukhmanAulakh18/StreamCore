plugins {
    java
    application
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

repositories { mavenCentral() }

dependencies {
    implementation(project(":engine"))
    implementation(libs.hdrhistogram)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj)
    testRuntimeOnly(libs.junit.launcher)
}

application {
    mainClass = "io.github.sukhmanaulakh18.streamcore.loadgen.LoadGen"
}

tasks.withType<JavaCompile> {
    options.compilerArgs.addAll(listOf("-Xlint:all,-serial", "-Werror"))
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// Embedded-server smoke run for CI: ~10 s of load, proves the tool end to end. Numbers are not published.
tasks.register<JavaExec>("smoke") {
    group = "verification"
    description = "Runs a short mixed workload against an in-process engine server (CI smoke; numbers are meaningless)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "io.github.sukhmanaulakh18.streamcore.loadgen.LoadGen"
    val data = layout.buildDirectory.dir("loadgen-smoke-data")
    val out = layout.buildDirectory.dir("loadgen-smoke")
    doFirst { delete(data) }
    args(
        "--embedded-server", data.get().asFile.path, "--workload", "mixed", "--rate", "200", "--connections", "2",
        "--duration", "5s", "--warmup", "1s", "--out", out.get().asFile.path, "--create-topic", "--partitions", "2",
    )
}
