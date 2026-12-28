@file:Suppress("ktlint:standard:kdoc")

pluginManagement {
    includeBuild("gradle/build-logic")
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "com.diffplug.spotless") {
                useModule("com.diffplug.spotless:spotless-plugin-gradle:${requested.version}")
            }
        }
    }
    repositories {
        google {
            content {
                excludeGroupByRegex("com\\.github\\.(komikku-app|NanoHttpd|null2264|tachiyomiorg)(\\..*)?")
            }
        }
        maven(url = "https://maven-central.storage-download.googleapis.com/maven2") {
            content {
                excludeGroupByRegex("com\\.github\\.(komikku-app|NanoHttpd|null2264|tachiyomiorg)(\\..*)?")
            }
        }
        maven(url = "https://plugins.gradle.org/m2/") {
            metadataSources {
                mavenPom()
                artifact()
            }
            content {
                excludeGroupByRegex("com\\.github\\.(komikku-app|NanoHttpd|null2264|tachiyomiorg)(\\..*)?")
            }
        }
        maven(url = "https://www.jitpack.io") {
            content {
                includeGroupByRegex("com\\.github\\.(komikku-app|NanoHttpd|null2264|tachiyomiorg)(\\..*)?")
            }
        }
    }
}

dependencyResolutionManagement {
    versionCatalogs {
        create("kei") {
            from(files("gradle/kei.versions.toml"))
        }
    }
    @Suppress("UnstableApiUsage")
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    @Suppress("UnstableApiUsage")
    repositories {
        google {
            content {
                excludeGroupByRegex("com\\.github\\.(komikku-app|NanoHttpd|null2264|tachiyomiorg)(\\..*)?")
            }
        }
        maven(url = "https://maven-central.storage-download.googleapis.com/maven2") {
            content {
                excludeGroupByRegex("com\\.github\\.(komikku-app|NanoHttpd|null2264|tachiyomiorg)(\\..*)?")
            }
        }
        maven(url = "https://www.jitpack.io") {
            content {
                includeGroupByRegex("com\\.github\\.(komikku-app|NanoHttpd|null2264|tachiyomiorg)(\\..*)?")
            }
        }
    }
}

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

rootProject.name = "Yuzono-Anime"

/**
 * Add or remove modules to load as needed for local development here.
 */
loadAllIndividualExtensions()
// loadIndividualExtension("all", "jellyfin")

/**
 * ===================================== COMMON CONFIGURATION ======================================
 */
include(":core")
include(":extensions-lib")
include(":compiler")

// Load all modules under /lib
File(rootDir, "lib").eachDir { include("lib:${it.name}") }

// Load all modules under /lib-multisrc
File(rootDir, "lib-multisrc").eachDir { include("lib-multisrc:${it.name}") }

/**
 * ======================================== HELPER FUNCTION ========================================
 */
fun loadAllIndividualExtensions() {
    File(rootDir, "src").eachDir { dir ->
        dir.eachDir { subdir ->
            loadIndividualExtension(dir.name, subdir.name)
        }
    }
}
fun loadIndividualExtension(lang: String, name: String) {
    include("src:$lang:$name")
}

fun File.eachDir(block: (File) -> Unit) {
    val files = listFiles() ?: return
    for (file in files) {
        if (file.isDirectory && file.name != ".gradle" && file.name != "build") {
            block(file)
        }
    }
}
