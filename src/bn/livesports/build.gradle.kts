import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Live Sports"
    className = "LiveSports"
    versionCode = 6
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "bn"
        baseUrl = "http://10.20.30.40"
        id = 8246513271928475192L
    }
}
