import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "2Dhive"
    className = "TwoDHive"
    versionCode = 11
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl {
            custom("https://2dhive.com")
        }
    }
}

dependencies {
    implementation(project(":lib:cloudflareinterceptor"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:okruextractor"))
}
