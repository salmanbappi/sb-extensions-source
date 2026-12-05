import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Flixer"
    className = "Flixer"
    versionCode = 10
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://flixer.gd"
    }
}

dependencies {
    implementation(project(":lib:unpacker"))
    implementation(project(":lib:vidsrcextractor"))
    implementation(project(":lib:playlistutils"))
}
