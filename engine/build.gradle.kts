plugins {
    application
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

repositories { mavenCentral() }

dependencies {
    implementation(libs.ratis.server)
    implementation(libs.ratis.netty)
    implementation(libs.ratis.client)
    runtimeOnly(libs.ratis.metrics.default)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj)
    testRuntimeOnly(libs.junit.launcher)
}

application {
    mainClass = "io.github.sukhmanaulakh18.streamcore.engine.demo.LogDemo"
}

tasks.withType<JavaCompile> {
    options.compilerArgs.addAll(listOf("-Xlint:all,-serial", "-Werror"))
}

// Randomized fault test (FaultTest): properties -Pfaults.* are passed to the test JVM as system properties.
val faultProps = listOf("faults.seeds", "faults.firstSeed", "faults.seed", "faults.faultMillis")

tasks.test {
    useJUnitPlatform()
    // -Dtests.seed=<n> replays a seeded property test (see Seeds in the test sources).
    System.getProperty("tests.seed")?.let { systemProperty("tests.seed", it) }
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    faultProps.forEach { p -> project.findProperty(p)?.let { systemProperty(p, it.toString()) } }
}

// Long run of the fault test: ./gradlew :engine:faultSoak -Pfaults.seeds=200 [-Pfaults.firstSeed=1000]
// Results: engine/build/faults/summary.txt and seeds.tsv. Not part of build or check.
tasks.register<Test>("faultSoak") {
    group = "verification"
    description = "Runs the randomized fault test with many seeds (default 100)."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform()
    filter { includeTestsMatching("*FaultTest") }
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    systemProperty("faults.seeds", project.findProperty("faults.seeds")?.toString() ?: "100")
    faultProps.filter { it != "faults.seeds" }.forEach { p -> project.findProperty(p)?.let { systemProperty(p, it.toString()) } }
    outputs.upToDateWhen { false }
}

tasks.register<JavaExec>("runServer") {
    group = "application"
    description = "Runs the experimental engine server (loopback by default; no auth, no TLS)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "io.github.sukhmanaulakh18.streamcore.engine.server.ServerMain"
    args = (project.findProperty("serverArgs") as String?)?.split(" ") ?: listOf("--data-dir", "build/streamcore-data")
}
