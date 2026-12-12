import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Moviebox"
    className = "MovieBox"
    versionCode = 1161
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "all"
        baseUrl = "https://moviebox.ph"
    }
}

dependencies {
    implementation(project(":lib:episodemetadatafetcher"))
    implementation(project(":lib:playlistutils"))
    implementation("com.github.NanoHttpd.nanohttpd:nanohttpd:nanohttpd-project-2.3.1")
}
