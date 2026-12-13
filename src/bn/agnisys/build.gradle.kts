import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AgniSYS"
    className = \"AgniSYS\"
    versionCode = 11014
    contentWarning = ContentWarning.MIXED
    libVersion = "16"
    theme = "jellyfin"

    source {
        lang = "bn"
        baseUrl { custom("http://182.252.81.180:8096") }
    }
}
