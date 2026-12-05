import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "ICC FTP"
    className = "IccFtp"
    versionCode = 1019
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "bn"
        baseUrl { custom("https://example.com") }
    }
}
