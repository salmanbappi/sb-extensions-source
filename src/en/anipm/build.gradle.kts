import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Ani.pm"
    className = "AniPm"
    versionCode = 10
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "en"
        baseUrl = "https://anipm.pk"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:episodemetadatafetcher"))
}
