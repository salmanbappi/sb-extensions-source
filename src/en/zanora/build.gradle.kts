import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Zanora"
    className = "Zanora"
    versionCode = 25
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://zanora.lol"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:megacloudextractor"))
    implementation(project(":lib:universalextractor"))
    implementation(project(":lib:m3u8server"))
}
