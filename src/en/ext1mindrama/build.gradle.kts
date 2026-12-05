import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "1MinDrama"
    className = "Onemindrama"
    versionCode = 5
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://1mindrama.net"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
