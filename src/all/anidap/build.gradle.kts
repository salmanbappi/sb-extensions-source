import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Anidap"
    className = "Anidap"
    versionCode = 29
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "all"
        baseUrl = "https://anidap.lol"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
