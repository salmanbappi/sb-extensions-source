import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Hianimes"
    className = "Hianimes"
    versionCode = 5
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl {
            custom("https://hianimes.se")
        }
    }
}

dependencies {
    implementation(project(":lib:universalextractor"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:m3u8server"))
}
