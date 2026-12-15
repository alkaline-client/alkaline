plugins {
    `java-library`
}

// The version store (src/main/resources/alkaline/version/versions.akvs) is written by tools/version-extract.
dependencies {
    api(project(":modules:config"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
