import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Gogoanime"
    className = "Gogoanime"
    versionCode = 10
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://gogoanime.or.at"
    }
}

dependencies {
    implementation(project(":lib:byseextractor"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:universalextractor"))
    implementation(project(":lib:vidmolyextractor"))
}
