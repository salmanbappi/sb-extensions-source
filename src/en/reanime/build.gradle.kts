import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "ReAnime"
    className = "ReAnime"
    versionCode = 61
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://flixcloud.cc"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:cloudflareinterceptor"))
    implementation(project(":lib:m3u8server"))
    implementation("org.nanohttpd:nanohttpd:2.3.1")
}
