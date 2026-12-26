plugins {
    alias(kei.plugins.multisrc)
}

dependencies {
    implementation(project(":lib:episodemetadatafetcher"))
    implementation(project(":lib:playlistutils"))
}

yuzono {
    baseVersionCode = 24
    libVersion = "16"
}
