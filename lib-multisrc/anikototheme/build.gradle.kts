plugins {
    alias(kei.plugins.multisrc)
}

yuzono {
    baseVersionCode = 13
    libVersion = "16"
}

dependencies {
    implementation(project(":lib:episodemetadatafetcher"))
}
