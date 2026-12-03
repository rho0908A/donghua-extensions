plugins {
    alias(kei.plugins.multisrc)
}

dependencies {
    api(project(":lib:dopeflixextractor"))
}

rho {
    baseVersionCode = 27
    libVersion = "14"
}
