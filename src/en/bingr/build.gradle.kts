import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Bingr"
    className = "BingrFactory"
    versionCode = 8
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        name = "Bingr (Anime)"
        lang = "en"
        // Current domains are listed at https://bingr.fans/
        baseUrl {
            mirrors(
                "https://bingr.ac",
                "https://bingr.st",
            )
        }
    }

    source {
        name = "Bingr (Movies & TV)"
        lang = "en"
        baseUrl {
            mirrors(
                "https://bingr.ac",
                "https://bingr.st",
            )
        }
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
