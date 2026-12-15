import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Nowhdtime"
    className = "Nowhdtime"
    versionCode = 13
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "bn"
        baseUrl {
            custom("https://nowhdtime.com.bd")
        }
        id = 673928172938476251L
    }
}

dependencies {
    implementation(project(":lib:vidsrcextractor"))
    implementation(project(":lib:doodextractor"))
}
