import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Roar zone tv"
    className = "RoarZoneTV"
    versionCode = 6
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "bn"
        baseUrl = "https://tv.roarzone.net"
        id = 84769302158234569L
    }
}
