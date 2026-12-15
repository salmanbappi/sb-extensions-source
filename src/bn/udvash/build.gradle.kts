import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Udvash"
    className = "Udvash"
    versionCode = 29
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "bn"
        baseUrl = "https://online.udvash-unmesh.com"
        id = 5181466391484419846L
    }
}
