import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "DhakaFlix 2"
    className = "DhakaFlixFactory"
    versionCode = 1228
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "bn"
        baseUrl = "http://172.16.50.10"
    }
}

dependencies {
    implementation(libs.coroutines.core)
}
