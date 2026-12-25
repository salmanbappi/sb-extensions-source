plugins {
    alias(kei.plugins.multisrc)
}

dependencies {
    implementation(project(":lib:episodemetadatafetcher"))
    implementation(project(":lib:playlistutils"))
}

yuzono {
    baseVersionCode = 21
    libVersion = "16"
}
