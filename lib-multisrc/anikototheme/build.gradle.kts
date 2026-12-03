plugins {
    alias(kei.plugins.multisrc)
}

dependencies {
    implementation(project(":lib:playlistutils"))
}

rho {
    baseVersionCode = 11
    libVersion = "16"
}
