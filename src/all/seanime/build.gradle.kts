import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Seanime"
    className = "Seanime"
    versionCode = 40
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "all"
        baseUrl = "https://graphql.anilist.co"
    }
}

dependencies {
    implementation(project(":lib:m3u8server"))
}
