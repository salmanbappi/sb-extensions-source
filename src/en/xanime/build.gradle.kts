import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Xanime"
    className = "Xanime"
    versionCode = 8
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://xanime.me"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
