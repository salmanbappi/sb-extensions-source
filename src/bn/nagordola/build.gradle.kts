import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Nagordola"
    className = "Nagordola"
    versionCode = 1034
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "bn"
        baseUrl = "https://cdn.nagordola.com.bd"
        id = 5181466391484419845L
    }
}
