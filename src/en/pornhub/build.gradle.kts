import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Pornhub"
    versionCode = 11
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        lang = "en"
        baseUrl {
            custom("https://www.pornhub.com")
        }
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
