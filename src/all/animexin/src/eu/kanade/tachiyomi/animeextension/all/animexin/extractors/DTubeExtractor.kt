package eu.kanade.tachiyomi.animeextension.all.animexin.extractors

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.utils.parseAs
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

class DTubeExtractor(private val client: OkHttpClient) {
    private val playlistUtils by lazy { PlaylistUtils(client) }

    suspend fun videosFromUrl(url: String, prefix: String = ""): List<Video> {
        val videoId = url.toHttpUrlOrNull()?.queryParameter("v") ?: return emptyList()

        val videoUrl = client.newCall(GET("$API_URL/videos/$videoId", apiHeaders))
            .awaitSuccess()
            .parseAs<DTubeVideo>()
            .videoUrl
            ?: return emptyList()

        val videoNameGen: (String) -> String = { quality ->
            if (prefix.isBlank()) "DTube - $quality" else "$prefix$quality"
        }

        return playlistUtils.extractFromHls(
            playlistUrl = videoUrl,
            referer = "$API_URL/",
            masterHeaders = apiHeaders,
            videoHeaders = apiHeaders,
            videoNameGen = videoNameGen,
        )
    }

    @Serializable
    private data class DTubeVideo(
        @SerialName("video_url") val videoUrl: String? = null,
    )

    companion object {
        private const val API_URL = "https://api.d.tube"

        private val apiHeaders = Headers.Builder()
            .set("Referer", "https://play.d.tube/")
            .build()
    }
}
