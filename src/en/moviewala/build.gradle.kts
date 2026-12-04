import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Moviewala"
    className = "Moviewala"
    versionCode = 13
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://moviewala.tv"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
