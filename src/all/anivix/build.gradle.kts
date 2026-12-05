import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Anivix"
    className = "Anivix"
    versionCode = 1012
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "all"
        baseUrl = "https://anivix.cc"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
