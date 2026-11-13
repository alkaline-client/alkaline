// A standalone build (decision 0029): the extractor never joins the client's build, classpath or distribution.
// It uses the client's modules:version (the store format) through a composite build and shares its pinned
// dependency versions. Run from the repository root: ./gradlew -p tools/version-extract run --args="..."
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
    }
    versionCatalogs {
        create("libs") {
            from(files("../../gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "version-extract"

includeBuild("../..")
