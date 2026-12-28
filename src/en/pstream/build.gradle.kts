import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "PStream"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        name = "P-Stream"
        lang = "en"
        baseUrl {
            custom("https://pee.st")
        }
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:vidsrcextractor"))
    implementation(project(":lib:universalextractor"))
}
