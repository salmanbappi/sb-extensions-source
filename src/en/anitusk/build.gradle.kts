import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Anitummy"
    className = "Anitusk"
    versionCode = 34
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://miruro.anifake.com"
    }
}

dependencies {
    implementation(project(":lib:unpacker"))
    implementation(project(":lib:vidhideextractor"))
    implementation(project(":lib:doodextractor"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:cloudflareinterceptor"))
    implementation(project(":lib:m3u8server"))
}
