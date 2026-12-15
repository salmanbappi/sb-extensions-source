import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Seanime"
    versionCode = 42
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        id = 85274903847291047L
        lang = "all"
        baseUrl = "https://graphql.anilist.co"
    }
}

dependencies {
    implementation(project(":lib:m3u8server"))
}
