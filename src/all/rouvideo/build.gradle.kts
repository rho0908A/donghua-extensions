import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

rho {
    name = "RouVideo"
    versionCode = 1
    contentWarning = ContentWarning.NSFW
    libVersion = "14"

    listOf("all", "zh", "en", "vi").forEach {
        source {
            lang = it
            baseUrl = "https://rou.video"
        }
    }

    deeplink {
        host("rou.video")
        path("/v/.*")
    }
}

dependencies {
    implementation("com.github.komikku-app.nanohttpd:nanohttpd:4ccb73a3c3334fbbca8a5ffac557aec609f87387")
}
