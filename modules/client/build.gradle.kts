plugins {
    `java-library`
}

dependencies {
    api(project(":modules:config"))
    implementation(project(":modules:game"))
    implementation(project(":modules:version"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}
