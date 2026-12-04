plugins {
    alias(kei.plugins.multisrc)
}

yuzono {
    baseVersionCode = 3
    libVersion = "16"
}

dependencies {
    implementation(project(":core"))
    implementation(libs.commons.text)
}
