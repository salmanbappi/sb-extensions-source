import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Donghua Realm"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "ar"
        baseUrl {
            custom("https://donghua-ar.me")
        }
    }
}

dependencies {
    implementation(project(":lib:byseextractor"))
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:googledriveextractor"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:universalextractor"))
}
