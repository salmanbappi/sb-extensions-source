import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Miruro.tv"
    className = "Miruro"
    versionCode = 19
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://www.miruro.tv"
    }
}

dependencies {
    implementation(project(":lib:anilib"))
    implementation(project(":lib:m3u8server"))
    implementation(project(":lib:cloudflareinterceptor"))
    implementation(project(":lib:megacloudextractor"))
    implementation(project(":lib:rapidcloudextractor"))
    implementation(project(":lib:universalextractor"))
}
