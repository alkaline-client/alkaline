import java.io.FileOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    application
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose)
}

kotlin {
    jvmToolchain(25)
}

val alkalinePlatform = extra["alkalinePlatform"] as String

listOf("compileClasspath", "runtimeClasspath").forEach { configName ->
    configurations.named(configName) {
        // ui-skiko-desktop pulls skiko-awt-runtime-all (~44 MB, every OS/arch); production ships only the target platform.
        exclude(group = "org.jetbrains.skiko", module = "skiko-awt-runtime-all")
    }
}

dependencies {
    implementation(project(":modules:client"))
    implementation(project(":modules:game"))
    implementation(project(":modules:version"))
    implementation(project(":modules:protocol-modern"))
    implementation(project(":modules:platform"))
    implementation(project(":modules:renderer"))
    implementation(project(":modules:ui"))
    implementation(project(":modules:audio"))
    implementation(project(":modules:music"))
    implementation(libs.lwjgl)
    implementation(libs.lwjgl.sdl)
    implementation(libs.lwjgl.vulkan)
    // Single-platform Skia natives for the in-game Compose layer (CPU raster; no AWT window or Material 2 needed).
    runtimeOnly("org.jetbrains.skiko:skiko-awt-runtime-$alkalinePlatform:${libs.versions.skiko.get()}")

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

application {
    mainClass = "alkaline.clientapp.ClientMain"
    // Compact object headers (JEP 519, a product option since JDK 25): 8-byte instead of 12-byte object headers.
    // Measured on the title screen: live heap 40.5 -> 37.8 MB (-7%); worlds hold many more small objects.
    applicationDefaultJvmArgs = listOf(
        "--enable-native-access=ALL-UNNAMED",
        "-XX:+UseCompactObjectHeaders",
        "-XX:+UseG1GC",
        "-XX:G1PeriodicGCInterval=5000",
        "-XX:MaxHeapFreeRatio=30",
        "-XX:MinHeapFreeRatio=10",
    )
}

tasks.jar {
    manifest.attributes("Implementation-Title" to "Alkaline", "Implementation-Version" to project.version)
}

val ffmpegClassifier = if (alkalinePlatform == "windows-x64") "windows-x86_64" else "linux-x86_64"
val ffmpegNativeFileName = "ffmpeg-${libs.versions.ffmpeg.get()}-$ffmpegClassifier.jar"

// Standalone distZip strips unused FFmpeg video/filter/device/CLI binaries (music decoding uses only avcodec,
// avformat, avutil, and swresample); launcher zips point directly to the unmodified upstream Maven Central jar.
val slimFfmpegNativeJar = tasks.register("slimFfmpegNativeJar") {
    val runtime = configurations.runtimeClasspath
    val outputFile = layout.buildDirectory.file("slim-libs/$ffmpegNativeFileName")
    inputs.files(runtime)
    outputs.file(outputFile)
    doLast {
        val source = runtime.get().files.firstOrNull { it.name == ffmpegNativeFileName }
            ?: error("Could not locate $ffmpegNativeFileName on runtimeClasspath.")
        val target = outputFile.get().asFile
        target.parentFile.mkdirs()
        val excluded = Regex(
            "(^|/)(lib)?(jni)?(avfilter|swscale|avdevice)([-\\.].*)?$" +
                "|(^|/)(ffmpeg|ffprobe)(\\.exe)?$" +
                "|^META-INF/native-image/[^/]+/jni(avfilter|swscale|avdevice)(/.*)?$",
        )
        ZipFile(source).use { zip ->
            ZipOutputStream(FileOutputStream(target)).use { out ->
                out.setLevel(9)
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (excluded.containsMatchIn(entry.name)) {
                        continue
                    }
                    val copy = ZipEntry(entry.name)
                    copy.time = entry.time
                    out.putNextEntry(copy)
                    if (!entry.isDirectory) {
                        zip.getInputStream(entry).use { it.copyTo(out) }
                    }
                    out.closeEntry()
                }
            }
        }
    }
}

distributions.main {
    contents {
        val slimJar = slimFfmpegNativeJar.map { it.outputs.files.singleFile }
        eachFile {
            if (name == ffmpegNativeFileName && file.canonicalFile != slimJar.get().canonicalFile) {
                exclude()
            }
        }
        into("lib") {
            from(slimJar)
        }
    }
}

// The release for Sulfur and anyone who unzips it: alkaline-<version>-<platform>.zip, holding bin/ and lib/.
tasks.distZip {
    archiveFileName = "alkaline-${project.version}-$alkalinePlatform.zip"
}

// Shared Mojang 1.8.9 client jar and asset index descriptors; nothing of Mojang's is redistributed in the zips.
val vanilla189ClientDownload = mapOf(
    "sha1" to "3870888a6c3d349d3771a3e9d16c9bf5e076b908",
    "size" to 8461484,
    "url" to "https://launcher.mojang.com/v1/objects/3870888a6c3d349d3771a3e9d16c9bf5e076b908/client.jar",
)

val vanilla18AssetIndex = mapOf(
    "id" to "1.8",
    "sha1" to "f6ad102bcaa53b1a58358f16e376d548d44933ec",
    "size" to 78494,
    "totalSize" to 114885064,
    "url" to "https://launchermeta.mojang.com/v1/packages/f6ad102bcaa53b1a58358f16e376d548d44933ec/1.8.json",
)

val launcherGameArguments = listOf(
    "--username", "\${auth_player_name}",
    "--version", "\${version_name}",
    "--gameDir", "\${game_directory}",
    "--assetsDir", "\${assets_root}",
    "--assetIndex", "\${assets_index_name}",
    "--uuid", "\${auth_uuid}",
    "--accessToken", "\${auth_access_token}",
    "--userType", "\${user_type}",
    "--versionType", "\${version_type}",
)

data class BundledLibrary(
    val name: String,
    val path: String,
    val flatName: String,
    val file: File,
    val local: Boolean,
    val downloadUrl: String,
)

fun mavenDownloadUrl(group: String, mavenPath: String): String =
    if (group == "androidx" || group.startsWith("androidx.")) {
        "https://dl.google.com/dl/android/maven2/$mavenPath"
    } else {
        "https://repo1.maven.org/maven2/$mavenPath"
    }

val bundleExternalLibraries = providers.gradleProperty("alkaline.bundleExternalLibraries")
    .map(String::toBoolean).orElse(false)

fun resolveBundledLibraries(
    version: String,
    appJarFile: File,
    artifacts: Collection<ResolvedArtifactResult>,
    includeExternalLocally: Boolean,
): List<BundledLibrary> {
    val result = mutableListOf<BundledLibrary>()
    val seenNames = linkedSetOf<String>()
    val seenFlatNames = linkedSetOf<String>()
    fun record(name: String, mavenPath: String, file: File, local: Boolean, downloadUrl: String) {
        if (!seenNames.add(name)) {
            return
        }
        val baseFlat = "${name.replace(':', '-').replace('/', '-')}.jar"
        var flatName = baseFlat
        var suffix = 2
        while (!seenFlatNames.add(flatName)) {
            flatName = "${baseFlat.removeSuffix(".jar")}-$suffix.jar"
            suffix++
        }
        result += BundledLibrary(name, mavenPath, flatName, file, local, downloadUrl)
    }

    // Start-script order: the client's jar first, then its resolved runtime classpath.
    record(
        "alkaline:game-client:$version",
        "alkaline/game-client/$version/game-client-$version.jar",
        appJarFile,
        local = true,
        downloadUrl = "",
    )
    for (artifact in artifacts) {
        val file = artifact.file
        when (val component = artifact.id.componentIdentifier) {
            is ModuleComponentIdentifier -> {
                val base = "${component.module}-${component.version}"
                val nameWithoutExt = file.nameWithoutExtension
                val classifier = if (nameWithoutExt.startsWith("$base-")) {
                    nameWithoutExt.removePrefix("$base-").ifEmpty { null }
                } else {
                    null
                }
                val coord = listOfNotNull(component.group, component.module, component.version, classifier)
                    .joinToString(":")
                val canonicalFileName = if (classifier != null) "$base-$classifier.jar" else "$base.jar"
                val mavenPath = "${component.group.replace('.', '/')}/${component.module}/${component.version}/$canonicalFileName"
                record(
                    coord,
                    mavenPath,
                    file,
                    local = includeExternalLocally,
                    downloadUrl = if (includeExternalLocally) "" else mavenDownloadUrl(component.group, mavenPath),
                )
            }
            is ProjectComponentIdentifier -> {
                val module = component.projectPath.removePrefix(":").replace(':', '-')
                record(
                    "alkaline:$module:$version",
                    "alkaline/$module/$version/$module-$version.jar",
                    file,
                    local = true,
                    downloadUrl = "",
                )
            }
            else -> error("No library path for $component ($file)")
        }
    }
    return result
}

// The same client as a version of Minecraft's own launcher, PCL2, or HMCL, unzipped into .minecraft:
// versions/Alkaline-<version>/ and libraries/alkaline/. Only Alkaline's own jars are bundled in the zip;
// public Maven Central / Google Maven libraries carry their verified URLs + SHA-1 so the launcher fetches and
// caches them like a standard Minecraft instance.
val minecraftLauncherFiles = tasks.register("minecraftLauncherFiles") {
    val version = project.version.toString()
    val id = "Alkaline-$version"
    val appJar = tasks.jar.flatMap { it.archiveFile }
    val runtime = configurations.runtimeClasspath.get().incoming.artifacts.resolvedArtifacts
    val includeExternal = bundleExternalLibraries
    val output = layout.buildDirectory.dir("minecraft-launcher")
    inputs.files(appJar, configurations.runtimeClasspath)
    inputs.property("bundleExternalLibraries", includeExternal)
    outputs.dir(output)
    doLast {
        val root = output.get().asFile
        root.deleteRecursively()
        val libraries = mutableListOf<Map<String, Any>>()
        for (lib in resolveBundledLibraries(version, appJar.get().asFile, runtime.get(), includeExternal.get())) {
            if (lib.local) {
                lib.file.copyTo(root.resolve("libraries/${lib.path}"), overwrite = true)
            }
            val sha1 = MessageDigest.getInstance("SHA-1").digest(lib.file.readBytes())
                .joinToString("") { "%02x".format(it) }
            val artifact = mapOf("path" to lib.path, "sha1" to sha1, "size" to lib.file.length(), "url" to lib.downloadUrl)
            libraries += mapOf("name" to lib.name, "downloads" to mapOf("artifact" to artifact))
        }
        val now = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()
        val json = mapOf(
            "id" to id,
            "type" to "release",
            "time" to now,
            "releaseTime" to now,
            "minimumLauncherVersion" to 21,
            "mainClass" to "alkaline.clientapp.ClientMain",
            "javaVersion" to mapOf("component" to "java-runtime-epsilon", "majorVersion" to 25),
            "downloads" to mapOf("client" to vanilla189ClientDownload),
            "assets" to "1.8",
            "assetIndex" to vanilla18AssetIndex,
            "arguments" to mapOf(
                "game" to launcherGameArguments,
                "jvm" to listOf(
                    "--enable-native-access=ALL-UNNAMED",
                    "-XX:+UseCompactObjectHeaders",
                    "-Dalkaline.minecraftJar=\${library_directory}/../versions/\${version_name}/\${version_name}.jar",
                    "-cp",
                    "\${classpath}",
                ),
            ),
            "libraries" to libraries,
        )
        root.resolve("versions/$id/$id.json").apply { parentFile.mkdirs() }
            .writeText(groovy.json.JsonOutput.prettyPrint(groovy.json.JsonOutput.toJson(json)) + "\n")
    }
}

val minecraftLauncherZip = tasks.register<Zip>("minecraftLauncherZip") {
    group = "distribution"
    description = "Packages the client for Official Launcher, PCL2, and HMCL."
    from(minecraftLauncherFiles)
    archiveFileName = "alkaline-${project.version}-$alkalinePlatform-minecraft-launcher.zip"
    destinationDirectory = layout.buildDirectory.dir("distributions")
}

// Importable instance archive for Prism Launcher / MultiMC / PolyMC: instance.cfg, mmc-pack.json,
// patches/net.minecraft.json, flat local libraries/ for Alkaline's own jars, and verified Maven URLs for public deps.
val prismLauncherFiles = tasks.register("prismLauncherFiles") {
    val version = project.version.toString()
    val platform = alkalinePlatform
    val appJar = tasks.jar.flatMap { it.archiveFile }
    val runtime = configurations.runtimeClasspath.get().incoming.artifacts.resolvedArtifacts
    val includeExternal = bundleExternalLibraries
    val output = layout.buildDirectory.dir("prism-launcher")
    inputs.files(appJar, configurations.runtimeClasspath)
    inputs.property("bundleExternalLibraries", includeExternal)
    outputs.dir(output)
    doLast {
        val root = output.get().asFile
        root.deleteRecursively()
        root.resolve(".minecraft").mkdirs()
        val libraries = mutableListOf<Map<String, Any>>()
        for (lib in resolveBundledLibraries(version, appJar.get().asFile, runtime.get(), includeExternal.get())) {
            if (lib.local) {
                lib.file.copyTo(root.resolve("libraries/${lib.flatName}"), overwrite = true)
                libraries += mapOf(
                    "name" to lib.name,
                    "MMC-hint" to "local",
                    "MMC-filename" to lib.flatName,
                )
            } else {
                val sha1 = MessageDigest.getInstance("SHA-1").digest(lib.file.readBytes())
                    .joinToString("") { "%02x".format(it) }
                val artifact = mapOf(
                    "path" to lib.path,
                    "sha1" to sha1,
                    "size" to lib.file.length(),
                    "url" to lib.downloadUrl,
                )
                libraries += mapOf("name" to lib.name, "downloads" to mapOf("artifact" to artifact))
            }
        }
        root.resolve("instance.cfg").writeText(
            """
            [General]
            ConfigVersion=1.2
            InstanceType=OneSix
            OverrideJavaArgs=true
            JvmArgs=--enable-native-access=ALL-UNNAMED -XX:+UseCompactObjectHeaders
            iconKey=default
            name=Alkaline $version
            notes=Alkaline $version ($platform). Requires Java 25.
            """.trimIndent() + "\n",
        )
        val mmcPack = mapOf(
            "components" to listOf(
                mapOf(
                    "cachedName" to "Alkaline",
                    "cachedVersion" to version,
                    "important" to true,
                    "uid" to "net.minecraft",
                    "version" to version,
                ),
            ),
            "formatVersion" to 1,
        )
        root.resolve("mmc-pack.json")
            .writeText(groovy.json.JsonOutput.prettyPrint(groovy.json.JsonOutput.toJson(mmcPack)) + "\n")

        val now = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()
        val patch = mapOf(
            "formatVersion" to 1,
            "name" to "Alkaline",
            "uid" to "net.minecraft",
            "version" to version,
            "releaseTime" to now,
            "type" to "release",
            "compatibleJavaMajors" to listOf(25),
            "compatibleJavaName" to "java-runtime-epsilon",
            "mainClass" to "alkaline.clientapp.ClientMain",
            "minecraftArguments" to launcherGameArguments.joinToString(" "),
            "assetIndex" to vanilla18AssetIndex,
            "mainJar" to mapOf(
                "name" to "com.mojang:minecraft:1.8.9:client",
                "downloads" to mapOf("artifact" to vanilla189ClientDownload),
            ),
            "libraries" to libraries,
        )
        root.resolve("patches/net.minecraft.json").apply { parentFile.mkdirs() }
            .writeText(groovy.json.JsonOutput.prettyPrint(groovy.json.JsonOutput.toJson(patch)) + "\n")
    }
}

val prismLauncherZip = tasks.register<Zip>("prismLauncherZip") {
    group = "distribution"
    description = "Packages the client as an importable Prism Launcher / MultiMC instance zip."
    from(prismLauncherFiles)
    includeEmptyDirs = true
    archiveFileName = "alkaline-${project.version}-$alkalinePlatform-prism.zip"
    destinationDirectory = layout.buildDirectory.dir("distributions")
}

tasks.register("launcherDistributions") {
    group = "distribution"
    description = "Builds third-party launcher archives (PCL2/HMCL/Official and Prism Launcher)."
    dependsOn(minecraftLauncherZip, prismLauncherZip)
}
