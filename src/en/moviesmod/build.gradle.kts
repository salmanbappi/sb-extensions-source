import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "MoviesMod"
    className = "MoviesMod"
    versionCode = 13
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://moviesmod.red"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
