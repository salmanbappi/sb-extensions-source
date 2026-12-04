import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Pornhub"
    className = "Pornhub"
    versionCode = 9
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://www.pornhub.com"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
