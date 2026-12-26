plugins {
    java
    application
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

repositories { mavenCentral() }

dependencies {
    implementation(platform(libs.spring.boot.bom))
    implementation(project(":client"))
    implementation(libs.picocli)
    testImplementation(testFixtures(project(":client")))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj)
    testRuntimeOnly(libs.junit.launcher)
}

application {
    applicationName = "streamcore"
    mainClass = "io.github.sukhmanaulakh18.streamcore.cli.Main"
}

tasks.withType<JavaCompile> {
    options.compilerArgs.addAll(listOf("-Xlint:all,-serial", "-Werror"))
}

// The version streamcore --version prints (ADR-0025).
tasks.processResources {
    val projectVersion = version.toString()
    inputs.property("version", projectVersion)
    filesMatching("**/version.properties") { expand("version" to projectVersion) }
}

// One runnable jar for the GitHub release (java -jar streamcore-cli-<version>.jar), with each dependency's notices.
tasks.register<Jar>("releaseJar") {
    archiveBaseName = "streamcore-cli"
    manifest { attributes("Main-Class" to application.mainClass.get(), "Multi-Release" to "true") }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(rootProject.files("LICENSE", "NOTICE")) { into("META-INF") }
    from(sourceSets.main.get().output)
    dependsOn(configurations.runtimeClasspath)
    from({ configurations.runtimeClasspath.get().map { zipTree(it) } }) {
        exclude("META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA")
        exclude("module-info.class", "META-INF/versions/*/module-info.class", "META-INF/MANIFEST.MF")
    }
    // zipTree is lazy, so this only names the jars; their contents are read when the task runs.
    configurations.runtimeClasspath.get().files.forEach { jar ->
        from(zipTree(jar)) {
            include("META-INF/LICENSE*", "META-INF/NOTICE*")
            eachFile { path = "META-INF/third-party/${jar.nameWithoutExtension}/$name" }
            includeEmptyDirs = false
        }
    }
}

tasks.test {
    useJUnitPlatform()
    systemProperty("project.version", version.toString())
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
