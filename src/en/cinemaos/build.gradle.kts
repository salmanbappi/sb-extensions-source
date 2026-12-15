import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Cinemaos"
    versionCode = 6
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        name = "CinemaOS"
        lang = "en"
        baseUrl = "https://cinemaos.live"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:vidsrcextractor"))
    implementation(project(":lib:universalextractor"))
}
