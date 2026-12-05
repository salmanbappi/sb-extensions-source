import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "DesiDubAnime"
    className = "Desidubanime"
    versionCode = 18
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "hi"
        baseUrl = "https://www.desidubanime.me"
    }
}

dependencies {
    implementation(project(":lib:byseextractor"))
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:buzzheavierextractor"))
    implementation(project(":lib:vidhideextractor"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:unpacker"))
    implementation(project(":lib:synchrony"))
}
