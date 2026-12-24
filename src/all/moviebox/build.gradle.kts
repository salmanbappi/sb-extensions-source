import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Moviebox"
    versionCode = 1164
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        id = 3508466391484419848L
        name = "MovieBox"
        lang = "all"
        baseUrl = "https://moviebox.ph"
    }
}

dependencies {
    implementation(project(":lib:episodemetadatafetcher"))
    implementation(project(":lib:playlistutils"))
    implementation("com.github.NanoHttpd.nanohttpd:nanohttpd:nanohttpd-project-2.3.1")
}
