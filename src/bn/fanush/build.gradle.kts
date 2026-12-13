import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Fanush"
    className = \"Fanush\"
    versionCode = 1016
    contentWarning = ContentWarning.SAFE
    libVersion = "16"
    theme = "jellyfin"

    source {
        lang = "bn"
        baseUrl { custom("http://103.132.95.221:8096") }
    }
}
