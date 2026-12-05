import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AniNeko"
    className = "AniNeko"
    versionCode = 15
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://anineko.to"
    }
}

dependencies {
    implementation(project(":lib:unpacker"))
    implementation(project(":lib:vidhideextractor"))
    implementation(project(":lib:doodextractor"))
    implementation(project(":lib:playlistutils"))
}
