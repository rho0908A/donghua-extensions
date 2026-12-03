import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

rho {
    name = "Donghua no Sekai"
    versionCode = 6
    contentWarning = ContentWarning.SAFE
    libVersion = "14"

    source {
        lang = "pt-BR"
        baseUrl = "https://donghuanosekai.com"
    }

    deeplink {
        path("/..*")
    }
}
