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
    testImplementation(libs.jqwik)
    testRuntimeOnly(libs.junit.launcher)
}

application {
    mainClass = "io.github.sukhmanaulakh18.streamcore.engine.demo.LogDemo"
}

tasks.withType<JavaCompile> {
    options.compilerArgs.addAll(listOf("-Xlint:all,-serial", "-Werror"))
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

tasks.register<JavaExec>("runServer") {
    group = "application"
    description = "Runs the experimental engine server (loopback by default; no auth, no TLS)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "io.github.sukhmanaulakh18.streamcore.engine.server.ServerMain"
    args = (project.findProperty("serverArgs") as String?)?.split(" ") ?: listOf("--data-dir", "build/streamcore-data")
}
