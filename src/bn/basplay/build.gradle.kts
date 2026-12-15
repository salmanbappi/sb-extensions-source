import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Bas play"
    className = "BasPlay"
    versionCode = 1440
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "bn"
        baseUrl = "http://103.87.212.46"
        id = 5181466391484419847L
    }
}
