plugins {
    alias(kei.plugins.multisrc)
}

dependencies {
    implementation(project(":lib:playlistutils"))
}

yuzono {
    baseVersionCode = 15
    libVersion = "16"
}
