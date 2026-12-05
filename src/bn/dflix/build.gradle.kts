import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Dflix"
    className = "Dflix"
    versionCode = 1058
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "bn"
        baseUrl = "https://dflix.discoveryftp.net"
    }
}
