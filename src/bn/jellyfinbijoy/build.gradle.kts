import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Bijoy"
    className = \"JellyfinBijoy\"
    versionCode = 1013
    contentWarning = ContentWarning.SAFE
    libVersion = "16"
    theme = "jellyfin"

    source {
        lang = "bn"
        baseUrl { custom("http://10.20.30.50") }
    }
}
