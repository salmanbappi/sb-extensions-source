import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "NetMirror"
    className = "NetMirror"
    versionCode = 1103
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "all"
        baseUrl = "https://net89.cc"
    }
}

dependencies {
    implementation(project(":lib:cloudflareinterceptor"))
    implementation(project(":lib:playlistutils"))
}
