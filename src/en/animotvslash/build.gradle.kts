import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "ANIMOTVSLASH"
    versionCode = 17
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl {
            custom("https://animotvslash.net")
        }
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:universalextractor"))
    implementation(project(":lib:streamwishextractor"))
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:byseextractor"))
    implementation(project(":lib:vidhideextractor"))
    implementation(project(":lib:vidaraextractor"))
    implementation(project(":lib:vidmolyextractor"))
    implementation(project(":lib:mp4uploadextractor"))
    implementation(project(":lib:abyssextractor"))
    implementation(project(":lib:hlsdash"))
}
