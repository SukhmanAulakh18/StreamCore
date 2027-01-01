plugins {
    java
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.cyclonedx)
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

repositories { mavenCentral() }

// The version the health endpoint reports (ADR-0025). The build time is left out so the jar does not change per build.
springBoot { buildInfo { excludes.add("time") } }

// A fixed file name whatever the version: the Dockerfile copies it by name.
tasks.bootJar { archiveFileName = "control-plane.jar" }

dependencies {
    implementation(project(":lab"))
    // Versions come from the Spring Boot BOM, used as a Gradle platform (no dependency-management plugin).
    // Flyway, Kafka, PostgreSQL and Testcontainers are pinned explicitly in libs.versions.toml.
    implementation(platform(libs.spring.boot.bom))
    implementation(libs.spring.boot.starter.webmvc)
    // Observability (ADR-0024): actuator on the management port, Prometheus metrics, OTLP traces.
    implementation(libs.spring.boot.starter.actuator)
    implementation(libs.spring.boot.micrometer.tracing.opentelemetry)
    implementation(libs.spring.boot.opentelemetry)
    implementation(libs.micrometer.tracing.bridge.otel)
    implementation(libs.opentelemetry.exporter.otlp)
    runtimeOnly(libs.micrometer.registry.prometheus)
    implementation(libs.spring.boot.starter.jdbc)
    implementation(libs.spring.boot.starter.flyway)
    implementation(libs.spring.boot.starter.security)
    implementation(libs.spring.boot.starter.security.oauth2.client)
    implementation(libs.spring.boot.starter.session.jdbc)
    implementation(libs.bouncycastle.bcprov)
    implementation(libs.webauthn4j.core)
    implementation(libs.flyway.core)
    implementation(libs.flyway.postgresql)
    implementation(libs.kafka.clients)
    implementation(libs.anthropic.java)
    implementation(libs.mcp) {
        // The tools validate their few string arguments themselves. The SDK's schema validator is only loaded on
        // demand and would move Jackson past the version Spring Boot manages.
        exclude(group = "com.networknt", module = "json-schema-validator")
    }
    runtimeOnly(libs.postgresql)

    testImplementation(platform(libs.spring.boot.bom))
    testImplementation(platform(libs.testcontainers.bom))
    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.spring.boot.starter.webmvc.test)
    testImplementation(libs.spring.security.test)
    testImplementation(libs.webauthn4j.test)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.kafka)
    testImplementation(libs.testcontainers.junit)
    testRuntimeOnly(libs.junit.launcher)
}

// -serial is disabled as in the engine: exceptions are never serialised.
tasks.withType<JavaCompile> {
    options.compilerArgs.addAll(listOf("-Xlint:all,-serial", "-Werror", "-parameters"))
}

tasks.test {
    useJUnitPlatform()
    // -Dtests.seed=<n> replays a seeded property test (see Seeds in the test sources).
    System.getProperty("tests.seed")?.let { systemProperty("tests.seed", it) }
    // Every test context gets its own management port (the default 9091 would collide between cached contexts).
    systemProperty("management.server.port", "0")
    systemProperty("openapi.path", rootProject.file("docs/api/openapi.yaml").absolutePath)
    systemProperty("roles.script", rootProject.file("deploy/postgres/init/01-roles.sh").absolutePath)
    systemProperty("project.root", rootProject.projectDir.absolutePath)
    systemProperty("project.version", version.toString())
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// -PconsoleDist=<dir> bundles a built web console (console/dist) into the jar under static/.
// Without it the jar has no console and "/" is a 404 problem response; the API works either way.
tasks.processResources {
    // The one source of the runbook the diagnostics read. Declared as an input so that a build without the file (a
    // Docker context that does not copy it) fails instead of producing a jar without it.
    val runbook = rootProject.file("docs/runbooks/kafka-incidents.md")
    inputs.file(runbook)
    from(runbook) { into("runbooks") }
    // The one source of the API description the running app serves at /openapi.yaml.
    val openapi = rootProject.file("docs/api/openapi.yaml")
    inputs.file(openapi)
    from(openapi) { into("api-docs") }
    (project.findProperty("consoleDist") as String?)?.let { dist ->
        from(file(dist)) { into("static") }
    }
}

// Downloads every external dependency without compiling anything, so the Docker build can cache them in a layer
// of their own and then build offline (see the Dockerfile). Project dependencies are skipped: they are built from source.
tasks.register("resolveDependencies") {
    val external = listOf(configurations.compileClasspath, configurations.runtimeClasspath).map { cfg ->
        cfg.get().incoming.artifactView { componentFilter { it is org.gradle.api.artifacts.component.ModuleComponentIdentifier } }.files
    }
    doLast { external.forEach { it.files } }
}

// Manual, costs money, needs ANTHROPIC_API_KEY (docs/diagnostics/evaluation.md). Nothing depends on this task, so
// neither build nor test ever runs it.
tasks.register<JavaExec>("diagnosticsModelEval") {
    group = "verification"
    description = "Scores the model on the diagnostics case set by calling the Anthropic API."
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "io.github.sukhmanaulakh18.streamcore.controlplane.diagnostics.eval.ModelEval"
    workingDir = projectDir
    args(listOf("model", "effort", "split", "runs", "cases", "baseline").map { project.findProperty(it)?.toString() ?: "" })
}

// SBOM of what the jar ships (./gradlew :control-plane:cyclonedxDirectBom, run by the CI images job).
tasks.cyclonedxDirectBom {
    includeConfigs.set(listOf("runtimeClasspath"))
}
