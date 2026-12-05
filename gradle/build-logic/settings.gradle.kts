pluginManagement {
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "com.diffplug.spotless") {
                useModule("com.diffplug.spotless:spotless-plugin-gradle:${requested.version}")
            }
        }
    }
    repositories {
        google()
        maven(url = "https://maven-central.storage-download.googleapis.com/maven2")
        maven(url = "https://repo1.maven.org/maven2")
        maven(url = "https://plugins.gradle.org/m2/") {
            metadataSources {
                mavenPom()
                artifact()
            }
        }
    }
}

dependencyResolutionManagement {
    @Suppress("UnstableApiUsage")
    repositories {
        google()
        maven(url = "https://maven-central.storage-download.googleapis.com/maven2")
        maven(url = "https://repo1.maven.org/maven2")
        maven(url = "https://plugins.gradle.org/m2/") {
            metadataSources {
                mavenPom()
                artifact()
            }
        }
    }
    versionCatalogs {
        create("libs") {
            from(files("../libs.versions.toml"))
        }
        create("kei") {
            from(files("../kei.versions.toml"))
        }
    }
}

rootProject.name = "build-logic"
