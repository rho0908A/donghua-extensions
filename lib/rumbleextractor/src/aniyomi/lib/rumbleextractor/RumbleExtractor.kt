package aniyomi.lib.rumbleextractor

import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import keiyoushi.utils.bodyString
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.OkHttpClient

class RumbleExtractor(private val client: OkHttpClient, private val headers: Headers) {

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val json = Json { ignoreUnknownKeys = true }

    fun videosFromUrl(url: String, prefix: String = ""): List<Video> {
        val id = extractRumbleId(url) ?: return emptyList()
        val sourceUrl = hlsUrl(id) ?: return emptyList()
        return playlistUtils.extractFromHls(sourceUrl, referer = url, subtitleList = emptyList(), videoNameGen = { q -> "$prefix $q" })
    }

    /**
     * The HLS playlist is not served under the embed id: the embed page's own player asks
     * [API_URL] for the stream, and the id it returns (`m-…`) is the one the playlist lives
     * under. A playlist built from the embed id answers 404 for every video, which the player
     * then reports as a failed load.
     */
    private fun hlsUrl(id: String): String? = runCatching {
        client.newCall(GET("$API_URL?request=video&ver=2&v=$id", headers))
            .execute()
            .takeIf { it.isSuccessful }
            ?.bodyString()
            ?.parseAs<RumbleVideo>(json)
            ?.u?.hls?.url
            ?.takeIf { it.startsWith("http") }
    }.getOrNull()

    private val regex by lazy { Regex("""rumble\.com/embed/v([a-zA-Z0-9]+)""") }

    private fun extractRumbleId(url: String): String? = regex.find(url)?.groupValues?.get(1)

    // A deleted upload is answered with the bare `false` instead of an object.
    @Serializable
    private data class RumbleVideo(val u: RumbleStreams? = null)

    @Serializable
    private data class RumbleStreams(val hls: RumbleHls? = null)

    @Serializable
    private data class RumbleHls(val url: String? = null)

    companion object {
        private const val API_URL = "https://rumble.com/embedJS/u3/"
    }
}
