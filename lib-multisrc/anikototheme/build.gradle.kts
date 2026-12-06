plugins {
    alias(kei.plugins.multisrc)
}

dependencies {
    implementation(project(":lib:playlistutils"))
}

rho {
    baseVersionCode = 12
    libVersion = "16"
}
