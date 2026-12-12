import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Anikoto"
    className = "Anikoto"
    versionCode = 66
    contentWarning = ContentWarning.SAFE
    libVersion = "16"
    theme = "anikototheme"

    source {
        lang = "all"
        baseUrl = "https://anikototv.bz"
    }
}
