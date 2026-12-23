import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AnimeNexus"
    versionCode = 3
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl {
            custom("https://anime.nexus")
        }
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:cloudflareinterceptor"))
    implementation(project(":lib:episodemetadatafetcher"))
}
