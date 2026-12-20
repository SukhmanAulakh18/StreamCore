plugins {
    java
    alias(libs.plugins.jmh)
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

repositories { mavenCentral() }

dependencies {
    implementation(project(":engine"))
    jmh(project(":engine"))
    jmh(libs.jmh.core)
    jmhAnnotationProcessor(libs.jmh.annprocess)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.withType<JavaCompile> {
    options.compilerArgs.addAll(listOf("-Xlint:all,-serial", "-Werror"))
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// -Pbench.smoke: one fork, one ~100 ms warm-up and one ~100 ms measurement iteration. Proves the benchmarks run; the
// numbers it produces mean nothing. Without it the @Warmup/@Measurement/@Fork annotations on each benchmark apply.
// -Pbench.include=<regex> selects benchmarks, -Pbench.profilers=jfr (comma separated) adds JMH profilers,
// -Pbench.params="name=v1,v2;name2=v" restricts @Param values. -Pbench.result=<file> writes the JMH JSON result there.
val smoke = providers.gradleProperty("bench.smoke").isPresent

jmh {
    jmhVersion = libs.versions.jmh.asProvider()
    if (smoke) {
        fork = 1
        warmupIterations = 1
        iterations = 1
        warmup = "100ms"
        timeOnIteration = "100ms"
    }
    // -Pbench.forks=N overrides the @Fork count of every benchmark (more forks tighten fork-to-fork error).
    providers.gradleProperty("bench.forks").orNull?.let { fork = it.toInt() }
    providers.gradleProperty("bench.include").orNull?.let { includes = listOf(it) }
    providers.gradleProperty("bench.profilers").orNull?.let { profilers = it.split(",") }
    providers.gradleProperty("bench.result").orNull?.let {
        resultFormat = "JSON"
        resultsFile = file(it)
    }
    // -Pbench.params="recordSize=100,1024;batch=16" restricts @Param values.
    providers.gradleProperty("bench.params").orNull?.let { spec ->
        spec.split(";").forEach { kv ->
            val (name, values) = kv.split("=", limit = 2)
            benchmarkParameters.put(name, objects.listProperty(String::class.java).value(values.split(",")))
        }
    }
    providers.gradleProperty("bench.jvmArgs").orNull?.let { jvmArgsAppend = it.split(" ") }
}
