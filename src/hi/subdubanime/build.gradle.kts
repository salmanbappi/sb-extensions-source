import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "SubDubAnime"
    className = "Subdubanime"
    versionCode = 7
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "hi"
        baseUrl = "https://blakiteapi.xyz"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
}
