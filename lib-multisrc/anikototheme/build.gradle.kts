plugins {
    alias(kei.plugins.multisrc)
}

yuzono {
    baseVersionCode = 14
    libVersion = "16"
}

dependencies {
    implementation(project(":lib:episodemetadatafetcher"))
}
