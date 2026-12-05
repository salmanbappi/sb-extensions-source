plugins {
    alias(kei.plugins.multisrc)
}

yuzono {
    baseVersionCode = 12
    libVersion = "16"
}

dependencies {
    implementation(project(":lib:episodemetadatafetcher"))
}
