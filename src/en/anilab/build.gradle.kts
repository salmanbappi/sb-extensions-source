import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AniLab"
    className = "AniLab"
    versionCode = 18
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://anilab2.amdapi.click/api"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:cloudflareinterceptor"))
    implementation(project(":lib:episodemetadatafetcher"))
}
