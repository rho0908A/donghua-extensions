package eu.kanade.tachiyomi.animeextension.all.rouvideo

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.utils.AnimeHttpLegacySource
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response

/**
 * rou.video. The site is server-rendered HTML now (it no longer ships the `__NEXT_DATA__` JSON
 * the old code read), and playback is a PNG-wrapped HLS playlist: the `/api/hls/<id>` redirect
 * returns a PNG whose `roUd` chunk holds the (sometimes deflated) playlist, and every segment is
 * another PNG with an uncompressed MPEG-TS chunk. [RouVideoProxy] unwraps both on localhost so the
 * player gets a normal m3u8.
 */
@Source
abstract class RouVideo : AnimeHttpLegacySource() {

    override val supportsLatest = true

    private val siteUrl: String get() = baseUrl.toHttpUrl().run { "$scheme://$host" }

    // ============================== Popular ===============================

    override fun popularAnimeRequest(page: Int): Request = GET("$siteUrl/v?order=$ORDER_LIKE&page=$page", headers)

    override fun popularAnimeParse(response: Response): AnimesPage = response.asJsoup().parseVideoCards()

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request = GET("$siteUrl/v?order=$ORDER_LATEST&page=$page", headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = popularAnimeParse(response)

    // =============================== Search ==============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        // A pasted video link opens that video directly.
        VIDEO_ID_REGEX.find(query)?.let { match ->
            return GET("$siteUrl/v/${match.groupValues[1]}", headers)
        }

        val url = "$siteUrl/search".toHttpUrl().newBuilder().apply {
            addQueryParameter("q", query.trim())
            addQueryParameter("page", page.toString())
        }.build()

        return GET(url, headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = popularAnimeParse(response)

    // =============================== Details ==============================

    override fun animeDetailsRequest(anime: SAnime): Request = GET("$siteUrl/v/${anime.url}", headers)

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        val tags = document.select("a[href^=/t/]")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        return SAnime.create().apply {
            url = response.request.url.pathSegments.lastOrNull().orEmpty()
            title = document.selectFirst("h1")?.text()?.trim().orEmpty()
            thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
            genre = tags.take(8).joinToString()
            author = tags.firstOrNull()
            artist = tags.firstOrNull()
            description = buildString {
                document.selectFirst("meta[property=og:description]")?.attr("content")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { append(it).append("\n\n") }
                if (tags.isNotEmpty()) append(tags.joinToString())
            }.trim().ifEmpty { null }
            status = SAnime.COMPLETED
            initialized = true
        }
    }

    // ============================== Episodes ==============================

    override fun episodeListRequest(anime: SAnime): Request = animeDetailsRequest(anime)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val id = response.request.url.pathSegments.lastOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: return emptyList()

        val title = response.asJsoup().selectFirst("h1")?.text()?.trim().orEmpty()

        return listOf(
            SEpisode.create().apply {
                url = id
                name = title.ifEmpty { "Video" }
                episode_number = 1f
            },
        )
    }

    // ============================ Video links =============================

    override fun videoListRequest(episode: SEpisode) = GET("$siteUrl/api/hls/${episode.url}", headers)

    override fun videoListParse(response: Response): List<Video> {
        val segments = response.request.url.pathSegments
        val id = segments.getOrNull(segments.indexOf("hls") + 1)
        val quality = HLS_QUALITY_REGEX.find(response.request.url.toString())
            ?.groupValues?.get(1)
            ?.let { "${it}p" }
        response.close()

        if (id.isNullOrBlank() || segments.indexOf("hls") < 0) return emptyList()

        // The playlist and its segments are PNG-wrapped, so they are served through localhost.
        val proxyUrl = RouVideoProxy.playlistUrl(client, siteUrl, id)

        return listOf(
            Video(
                videoUrl = proxyUrl,
                videoTitle = quality ?: "HLS",
            ),
        )
    }

    // ============================= Utilities ==============================

    private fun org.jsoup.nodes.Document.parseVideoCards(): AnimesPage {
        val animes = select("a[href^=/v/]").mapNotNull { card ->
            val id = card.attr("href").substringAfter("/v/", "").substringBefore("?")
            if (!id.matches(CARD_ID_REGEX)) return@mapNotNull null

            val title = card.selectFirst("h3")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: card.selectFirst("img")?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null

            val image = card.selectFirst("img")
            val quality = card.selectFirst("span")?.text()?.trim()
                ?.takeIf { QUALITY_BADGE_REGEX.matches(it) }
                ?.replace("P", "p")

            SAnime.create().apply {
                url = id
                this.title = title
                thumbnail_url = image?.attr("abs:src")?.ifEmpty { image.attr("src") }
                description = quality
                initialized = true
            }
        }.distinctBy { it.url }

        return AnimesPage(animes, animes.isNotEmpty())
    }

    private companion object {
        private const val ORDER_LIKE = "likeCount"
        private const val ORDER_LATEST = "createdAt"

        private val CARD_ID_REGEX = Regex("""[a-z0-9]{15,}""")
        private val VIDEO_ID_REGEX = Regex("""rou\.video/v/([a-z0-9]{15,})""")
        private val QUALITY_BADGE_REGEX = Regex("""\d{3,4}\s*[Pp]""")
        private val HLS_QUALITY_REGEX = Regex("""-(\d{3,4})/""")
    }
}
