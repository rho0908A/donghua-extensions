package eu.kanade.tachiyomi.animeextension.all.animexin.extractors

import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import uy.kohesive.injekt.injectLazy

/**
 * Reads the `cdn.jwplayer.com/players/<media>-<player>.html` embeds used by some older episodes.
 *
 * The player page itself only holds a script shell, so the sources and the subtitle tracks are
 * read from the media endpoint, which lists one entry per quality and one per subtitle language.
 */
class JWPlayerExtractor(private val client: OkHttpClient) {

    private val json: Json by injectLazy()

    fun videosFromUrl(url: String, prefix: String): List<Video> {
        val mediaId = url.substringAfter("/players/", "")
            .substringBefore(".html")
            .substringBefore("-")
        if (mediaId.isEmpty()) return emptyList()

        val body = client.newCall(GET("https://cdn.jwplayer.com/v2/media/$mediaId")).execute().body.string()
        val playlist = json.decodeFromString<JsonObject>(body)["playlist"]
            ?.jsonArray?.firstOrNull()?.jsonObject
            ?: return emptyList()

        val subtitles = playlist["tracks"]?.jsonArray.orEmpty().mapNotNull { track ->
            val obj = track.jsonObject
            val file = obj["file"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            Track(file, obj["label"]?.jsonPrimitive?.contentOrNull.orEmpty())
        }

        return playlist["sources"]?.jsonArray.orEmpty().mapNotNull { source ->
            val obj = source.jsonObject
            val file = obj["file"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val label = obj["label"]?.jsonPrimitive?.contentOrNull ?: "Auto"
            Video(
                videoUrl = file,
                videoTitle = "$prefix$label",
                subtitleTracks = subtitles,
            )
        }
    }
}
