plugins {
    application
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

dependencies {
    // Substituted by the included Alkaline build: the store reader/writer and the JSON parser.
    implementation("alkaline:version")
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(25)
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}

tasks.test {
    useJUnitPlatform()
    // The tests encode whole 26.x trees, as the tool does; same heap as `run`.
    maxHeapSize = "768m"
}

application {
    mainClass = "alkaline.extract.VersionExtract"
    applicationDefaultJvmArgs = listOf("-Xmx768m")
}

// Paths in commands are relative to the repository root.
tasks.named<JavaExec>("run") {
    workingDir = rootDir.resolve("../..")
}
