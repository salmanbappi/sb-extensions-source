import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Itachi"
    className = "Itachi"
    versionCode = 12
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://graphql.anilist.co"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:vidhideextractor"))
    implementation(project(":lib:m3u8server"))
}
