import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AniWave (Unoriginal)"
    className = "AniWave"
    versionCode = 26
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://mewcdn.online"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
