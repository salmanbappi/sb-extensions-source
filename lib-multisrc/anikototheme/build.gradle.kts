plugins {
    alias(kei.plugins.multisrc)
}

dependencies {
    implementation(project(":lib:episodemetadatafetcher"))
    implementation(project(":lib:playlistutils"))
}

yuzono {
    baseVersionCode = 23
    libVersion = "16"
}
