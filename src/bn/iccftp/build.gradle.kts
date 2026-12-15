import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "ICC FTP"
    className = "IccFtp"
    versionCode = 1021
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "bn"
        baseUrl {
            custom("http://10.16.100.244")
        }
        id = 84726193058274619L
    }
}
