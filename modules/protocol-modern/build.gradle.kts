plugins {
    `java-library`
}

// The modern protocol family (decision 0029): Minecraft 26.3 and later, packet ids from modules:version.
dependencies {
    api(project(":modules:game"))
    api(project(":modules:version"))
    implementation(libs.fastutil.core)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
}
