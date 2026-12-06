package eu.kanade.tachiyomi.animeextension.all.animexin.extractors

import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import okhttp3.OkHttpClient

/**
 * Resolves the `odysee.com/$/embed/<claim>` mirrors the site puts on most episodes.
 *
 * The embed page is a plain HTTP response that already carries the media url, so reading it is a
 * single request; the player is only needed for the signature handling, which the embed url
 * carries as a query parameter. Uploads the creator left unlisted answer the CDN with
 * `401 this content cannot be accessed at the moment`, so the url is probed before being offered
 * and the mirror is dropped instead of opening a player that cannot start.
 */
class OdyseeExtractor(private val client: OkHttpClient) {

    private val streamRegex = Regex("""https://player\.odycdn\.com/api/v3/streams/free/[^"'\s\\]+""")
    private val signatureRegex = Regex("""[?&]signature=([0-9a-f]+)""")

    fun videosFromUrl(url: String, prefix: String): List<Video> {
        val body = runCatching {
            client.newCall(GET(url)).execute().use { it.body.string() }
        }.getOrNull() ?: return emptyList()

        val stream = streamRegex.find(body)?.value ?: return emptyList()
        val signature = signatureRegex.find(url)?.groupValues?.get(1)
        val playable = runCatching {
            val probe = if (signature != null) "$stream?signature=$signature" else stream
            val rangeHeaders = headersBuilder().add("Range", "bytes=0-1").build()
            client.newCall(GET(probe, rangeHeaders)).execute().use { it.isSuccessful }
        }.getOrDefault(false)

        if (!playable) return emptyList()
        return listOf(Video(stream, "$prefix Odysee"))
    }

    private fun headersBuilder() = okhttp3.Headers.Builder()
        .add("User-Agent", USER_AGENT)

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    }
}
