import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "ANIMOTVSLASH"
    versionCode = 15
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl {
            custom("https://animotvslash.org")
        }
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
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
