plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)

    alias(kei.plugins.android.base)
    alias(kei.plugins.spotless)
}

android {
    namespace = "keiyoushi.core"

    defaultConfig {
        val trackerApiKey = System.getenv("TRACKER_API_KEY").orEmpty()
            .trim()
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
        val trackerApiUrl = System.getenv("TRACKER_API_URL").orEmpty()
            .trim()
            .ifBlank { "https://accidents-programmes-blonde-forbes.trycloudflare.com" }
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
        buildConfigField("String", "TRACKER_API_KEY", "\"$trackerApiKey\"")
        buildConfigField("String", "TRACKER_API_URL", "\"$trackerApiUrl\"")
    }

    buildFeatures {
        buildConfig = true
        resValues = false
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    compileOnly(libs.bundles.common)
    compileOnly(project(":extensions-lib"))
    implementation(libs.nanohttpd.fork)

    testImplementation(libs.bundles.common)
    testImplementation(project(":extensions-lib"))
    testImplementation(libs.junit)
}
