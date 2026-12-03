plugins {
    alias(kei.plugins.multisrc)
}

rho {
    baseVersionCode = 8
    libVersion = "14"

    deeplink {
        path("/..*")
    }
}
