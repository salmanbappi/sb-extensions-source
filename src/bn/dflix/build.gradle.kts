import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Dflix"
    className = "Dflix"
    versionCode = 1059
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "bn"
        baseUrl = "https://dflix.discoveryftp.net"
        id = 5181466391484419844L
    }
}
