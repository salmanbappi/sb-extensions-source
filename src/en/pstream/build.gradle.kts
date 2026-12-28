import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "PStream"
    versionCode = 2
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
    implementation(project(":lib:m3u8server"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:vidsrcextractor"))
    implementation(project(":lib:universalextractor"))
}
