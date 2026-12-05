import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Nowhdtime"
    className = "Nowhdtime"
    versionCode = 11
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "bn"
        baseUrl = "https://new.vidnest.fun"
    }
}

dependencies {
    implementation(project(":lib:vidsrcextractor"))
    implementation(project(":lib:doodextractor"))
}
