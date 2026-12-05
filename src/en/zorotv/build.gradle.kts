import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "ZoroTv"
    className = "ZoroTv"
    versionCode = 46
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://www.zorotv.se"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:bloggerextractor"))
    implementation(project(":lib:universalextractor"))
    implementation(project(":lib:unpacker"))
}
