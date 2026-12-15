import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "InfoMedia"
    className = "InfoMedia"
    versionCode = 1013
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "bn"
        baseUrl = "http://103.225.94.27"
        id = 3615736726452648083L
    }
}
