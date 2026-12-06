plugins {
    alias(kei.plugins.multisrc)
}

dependencies {
    api(project(":lib:dopeflixextractor"))
}

rho {
    baseVersionCode = 28
    libVersion = "14"
}
