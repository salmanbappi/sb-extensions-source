import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Cinejoy"
    className = "Cinejoy"
    versionCode = 12
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://cinejoy.pk"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
