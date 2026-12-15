plugins {
    `java-library`
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(25)
}

val jmhSourceSet = sourceSets.create("jmh") {
    java.srcDir("src/jmh/java")
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += output + compileClasspath + sourceSets.main.get().runtimeClasspath
}

dependencies {
    implementation(libs.fastutil.core)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)

    // JMH is isolated to the module-local benchmark source set.
    add("jmhImplementation", "org.openjdk.jmh:jmh-core:1.37")
    add("jmhImplementation", libs.fastutil.core)
    add("jmhAnnotationProcessor", "org.openjdk.jmh:jmh-generator-annprocess:1.37")
}

tasks.test {
    useJUnitPlatform()
}

tasks.register<JavaExec>("jmh") {
    group = "benchmark"
    description = "Runs the isolated game-state JMH benchmarks."
    dependsOn(tasks.named(jmhSourceSet.classesTaskName))
    classpath = jmhSourceSet.runtimeClasspath
    mainClass.set("org.openjdk.jmh.Main")
    val jmhArgs = providers.gradleProperty("jmhArgs").orNull
    args(jmhArgs?.split(" ") ?: listOf("alkaline.game.world.ClientWorldCopyBenchmark"))
}
