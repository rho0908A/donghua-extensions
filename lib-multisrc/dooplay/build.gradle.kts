plugins {
    alias(kei.plugins.multisrc)
}

rho {
    baseVersionCode = 4
    libVersion = "14"

    deeplink {
        path("/.*/..*")
    }
}
