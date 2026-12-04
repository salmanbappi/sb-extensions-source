import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Movies2Watch"
    className = "Movies2watch"
    versionCode = 15
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://movies2watch.vc"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:vidmolyextractor"))
    implementation(project(":lib:byseextractor"))
    implementation(project(":lib:doodextractor"))
    implementation(project(":lib:streamtapeextractor"))
    implementation(project(":lib:filemoonextractor"))
}
