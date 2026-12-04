import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Movix"
    className = "Movix"
    versionCode = 1018
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "all"
        baseUrl = "https://hdmovix.cc"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
