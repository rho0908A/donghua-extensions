plugins {
    alias(kei.plugins.multisrc)
}

dependencies {
    api(project(":lib:playlistutils"))
}

rho {
    baseVersionCode = 10
    libVersion = "16"
}
