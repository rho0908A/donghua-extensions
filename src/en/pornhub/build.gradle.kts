import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

rho {
    name = "Pornhub"
    versionCode = 1
    contentWarning = ContentWarning.NSFW
    libVersion = "14"

    source {
        lang = "en"
        baseUrl = "https://www.pornhub.com"
    }
}

dependencies {
    implementation(project(":lib:playlistutils"))
}
