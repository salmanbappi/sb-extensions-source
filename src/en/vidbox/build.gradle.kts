import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Vidbox"
    className = "Vidbox"
    versionCode = 5
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://vidbox.vc"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:vidsrcextractor"))
    implementation(project(":lib:universalextractor"))
}
