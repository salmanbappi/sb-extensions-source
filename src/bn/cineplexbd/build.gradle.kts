import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Cineplexbd"
    className = "CineplexBD"
    versionCode = 1069
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "bn"
        baseUrl = "http://cineplexbd.net"
        id = 5181466391484419848L
    }
}
