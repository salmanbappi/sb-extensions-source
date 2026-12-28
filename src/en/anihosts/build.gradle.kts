import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AniHosts"
    versionCode = 5
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl {
            custom("https://anihosts.xyz")
        }
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation("org.nanohttpd:nanohttpd:2.3.1")
}
