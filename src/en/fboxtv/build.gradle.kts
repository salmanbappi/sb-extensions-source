import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "FboxTV"
    className = "Fboxtv"
    versionCode = 4
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://moviesapi.to"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:universalextractor"))
}
