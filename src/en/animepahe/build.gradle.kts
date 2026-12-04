import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AnimePahe"
    className = "AnimePahe"
    versionCode = 88
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://kwik.cx"
    }
}

dependencies {
    implementation(project(":lib:unpacker"))
}
