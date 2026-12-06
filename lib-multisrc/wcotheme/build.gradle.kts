plugins {
    alias(kei.plugins.multisrc)
}

dependencies {
    api(project(":lib:playlistutils"))
}

rho {
    baseVersionCode = 11
    libVersion = "16"
}
