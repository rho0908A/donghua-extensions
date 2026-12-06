package eu.kanade.tachiyomi.animeextension.all.animexin

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import aniyomi.lib.dailymotionextractor.DailymotionExtractor
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.gdriveplayerextractor.GdrivePlayerExtractor
import aniyomi.lib.megaextractor.MegaExtractor
import aniyomi.lib.okruextractor.OkruExtractor
import aniyomi.lib.omniembedextractor.OmniEmbedExtractor
import aniyomi.lib.rumbleextractor.RumbleExtractor
import aniyomi.lib.streamwishextractor.StreamWishExtractor
import aniyomi.lib.universalextractor.UniversalExtractor
import aniyomi.lib.vidhideextractor.VidHideExtractor
import eu.kanade.tachiyomi.animeextension.all.animexin.extractors.DTubeExtractor
import eu.kanade.tachiyomi.animeextension.all.animexin.extractors.JWPlayerExtractor
import eu.kanade.tachiyomi.animeextension.all.animexin.extractors.OdyseeExtractor
import eu.kanade.tachiyomi.animeextension.all.animexin.extractors.VidstreamingExtractor
import eu.kanade.tachiyomi.animeextension.all.animexin.extractors.YouTubeExtractor
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.animestream.AnimeStream
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.utils.addListPreference
import keiyoushi.utils.delegate
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.useAsJsoup
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import org.jsoup.nodes.Document
import java.util.concurrent.Semaphore

@Source
abstract class AnimeXin : AnimeStream() {
    // =========================== Anime Details ============================
    override fun getAnimeDescription(document: Document): String? {
        val description = super.getAnimeDescription(document) ?: return null
        val englishIdx = description.indexOf("English", ignoreCase = true)
        val indonesiaIdx = description.indexOf("Indonesia", ignoreCase = true)

        return if (englishIdx != -1 && indonesiaIdx != -1 && englishIdx < indonesiaIdx) {
            val isIndo = preferences.langPref == "Indonesia"
            val result = if (isIndo) {
                description.substring(indonesiaIdx + "Indonesia".length)
            } else {
                description.substring(englishIdx + "English".length, indonesiaIdx)
            }
            result.trim().removePrefix(":").trim()
        } else {
            description
        }
    }

    // ============================ Video Links =============================
    private val dailymotionExtractor by lazy { DailymotionExtractor(client, headers) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val gdrivePlayerExtractor by lazy { GdrivePlayerExtractor(client) }
    private val megaExtractor by lazy { MegaExtractor(client, headers) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val rumbleExtractor by lazy { RumbleExtractor(client, headers) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val dTubeExtractor by lazy { DTubeExtractor(client) }
    private val jwPlayerExtractor by lazy { JWPlayerExtractor(client) }
    private val odyseeExtractor by lazy { OdyseeExtractor(client) }
    private val omniEmbedExtractor by lazy { OmniEmbedExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    // The WebView behind [UniversalExtractor] cannot run several extractions at once, and the
    // mirror list is resolved in parallel, so only one mirror at a time may use it.
    private val universalLock = Semaphore(1)
    private val vidstreamingExtractor by lazy { VidstreamingExtractor(client) }
    private val youTubeExtractor by lazy { YouTubeExtractor(client) }

    // The site ships its server list as `<select class="mirror">` options whose `value` is the
    // base64-encoded iframe, with no `data-index` attribute, so the theme's selector finds none.
    override fun videoListSelector() = buildList {
        add("select.mirror > option[data-index]")
        add("select.mirror > option[value]:not([value=''])")
        add("ul.mirror a[data-em]")
    }.joinToString(", ")

    // Episodes whose streaming mirrors have been taken down still ship direct downloads
    // (one MediaFire file per subtitle language), so serve those as playable videos too.
    override fun videoListParse(response: Response): List<Video> {
        val document = response.useAsJsoup()

        val sources = document.select(videoListSelector())
            .parallelCatchingFlatMapBlocking { element ->
                listOf(element.text() to getHosterUrl(element))
            }

        // Every episode ships one clean "All Sub" upload on several hosts, and only Dailymotion
        // carries its subtitle tracks. Its player is geo-blocked in some countries, so the tracks
        // are handed to the episode's other "All Sub" mirrors, which play without them otherwise.
        val softSubtitles = sources
            .firstOrNull { (name, url) -> name.contains("All Sub", true) && url.contains("dailymotion") }
            ?.second
            ?.let { dailymotionExtractor.subtitleTracksFromUrl(it) }
            .orEmpty()

        val mirrors = sources.parallelCatchingFlatMapBlocking { (name, url) ->
            getVideoList(url, name).map { video ->
                if (softSubtitles.isEmpty() || video.subtitleTracks.isNotEmpty() || !name.contains("All Sub", true)) {
                    video
                } else {
                    video.copy(subtitleTracks = softSubtitles)
                }
            }
        }

        val downloads = document.select(DOWNLOAD_BLOCK_SELECTOR)
            .flatMap { block ->
                val language = block.selectFirst("h3")?.text()?.removePrefix("Subtitle ")?.trim().orEmpty()
                val quality = block.selectFirst("strong")?.text()?.trim().orEmpty()
                block.select(DOWNLOAD_LINK_SELECTOR).map { link ->
                    val href = link.attr("href")
                    // A block holds every language's uploads ("Subtitle Indonesia" for both the
                    // `_indo` and `_eng` files), so the file name is what tells them apart.
                    val fileLanguage = languageFromFileName(href) ?: language
                    href to "$fileLanguage $quality".trim()
                }
            }
            .parallelCatchingFlatMapBlocking { (pageUrl, label) -> mediaFireVideos(pageUrl, label) }

        return downloads + mirrors
    }

    private fun languageFromFileName(url: String): String? {
        val fileName = url.substringAfterLast('/').substringBefore('?').lowercase()
        return when {
            LANGUAGE_REGEXES[0].containsMatchIn(fileName) -> "English"
            LANGUAGE_REGEXES[1].containsMatchIn(fileName) -> "Indonesia"
            else -> null
        }
    }

    private suspend fun mediaFireVideos(pageUrl: String, label: String): List<Video> {
        val directUrl = runCatching {
            client.newCall(GET(pageUrl)).awaitSuccess().useAsJsoup()
                .selectFirst("a#downloadButton")?.attr("href")
        }.getOrNull()

        if (directUrl.isNullOrBlank() || !directUrl.startsWith("http")) return emptyList()

        return listOf(
            Video(
                videoUrl = directUrl,
                videoTitle = "Download $label",
                headers = mediaFireHeaders,
            ),
        )
    }

    override suspend fun getVideoList(url: String, name: String): List<Video> {
        val prefix = "$name - "
        val videoUrl = if (url.startsWith("//")) "https:$url" else url
        val host = videoUrl.toHttpUrlOrNull()?.host.orEmpty().removePrefix("www.")

        return when {
            host == "ok.ru" || host.endsWith(".ok.ru") ->
                okruExtractor.videosFromUrl(videoUrl, prefix)

            host.endsWith("dailymotion.com") ->
                dailymotionExtractor.videosFromUrl(videoUrl, prefix)

            host == "mega.nz" || host == "mega.co.nz" ->
                megaExtractor.videosFromUrl(videoUrl, prefix)

            host == "rumble.com" || host.endsWith(".rumble.com") ->
                rumbleExtractor.videosFromUrl(videoUrl, prefix)

            host == "d.tube" || host.endsWith(".d.tube") ->
                dTubeExtractor.videosFromUrl(videoUrl, prefix)

            STREAMWISH_HOSTS.containsHost(host) ->
                streamWishExtractor.videosFromUrl(videoUrl, prefix)

            VIDHIDE_HOSTS.containsHost(host) ->
                vidHideExtractor.videosFromUrl(videoUrl) { "$prefix$it" }

            host in DOOD_HOSTS -> doodExtractor.videosFromUrl(videoUrl, name)

            videoUrl.contains("gdriveplayer") -> {
                val gdriveHeaders = headersBuilder()
                    .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
                    .build()
                gdrivePlayerExtractor.videosFromUrl(videoUrl, name, gdriveHeaders)
            }

            host == "youtube.com" || host.endsWith(".youtube.com") || host == "youtu.be" ->
                youTubeExtractor.videosFromUrl(videoUrl, prefix)

            videoUrl.contains("vidstreaming") || videoUrl.contains("gogostream") ||
                videoUrl.contains("gogo-play") || videoUrl.contains("gogo-stream") ||
                videoUrl.contains("streamani") ->
                vidstreamingExtractor.videosFromUrl(videoUrl, prefix)

            host == "cdn.jwplayer.com" || videoUrl.contains("cdn.jwplayer.com") ->
                jwPlayerExtractor.videosFromUrl(videoUrl, prefix)

            host == "odysee.com" || host.endsWith(".odysee.com") ->
                odyseeExtractor.videosFromUrl(videoUrl, prefix)

            // fembed's domain is parked and serves an unrelated news page, so every mirror on it
            // is gone; answering straight away keeps the source list from waiting on a WebView.
            host == "fembed.com" || host.endsWith(".fembed.com") -> emptyList()

            else -> fallbackVideos(videoUrl, name, prefix)
        }
    }

    /**
     * The site rotates mirror domains and most of them are the same few engines, so an unknown
     * host is tried against each engine by what its page serves rather than by hostname: the
     * Dood clones (`myvidplay`, `vide0`, `do7go`, `vidply`, `d0000d`, …) even redirect to a
     * playmogo host, which [DoodExtractor] follows itself.
     */
    private suspend fun fallbackVideos(url: String, name: String, prefix: String): List<Video> {
        val dood = runCatching { doodExtractor.videosFromUrl(url, name) }.getOrDefault(emptyList())
        if (dood.isNotEmpty()) return dood

        val streamWish = runCatching { streamWishExtractor.videosFromUrl(url, prefix) }.getOrDefault(emptyList())
        if (streamWish.isNotEmpty()) return streamWish

        val vidHide = runCatching { vidHideExtractor.videosFromUrl(url) { "$prefix$it" } }.getOrDefault(emptyList())
        if (vidHide.isNotEmpty()) return vidHide

        val omni = runCatching { omniEmbedExtractor.extractVideos(url, prefix, emptyList()) }.getOrDefault(emptyList())
        if (omni.isNotEmpty()) return omni

        // Last resort for the hosts that only build their player with JavaScript on the page:
        // Odysee, Terabox, Fembed, StreamSB, gdplayer and the rest of the rotating players.
        universalLock.acquire()
        return try {
            runCatching { universalExtractor.videosFromUrl(url, headers, prefix = prefix) }.getOrDefault(emptyList())
        } finally {
            universalLock.release()
        }
    }

    override fun headersBuilder() = super.headersBuilder()
        .set("Referer", "$baseUrl/")

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        super.setupPreferenceScreen(screen) // Quality preferences

        screen.addListPreference(
            key = PREF_LANG_KEY,
            title = PREF_LANG_TITLE,
            entries = PREF_LANG_VALUES,
            entryValues = PREF_LANG_VALUES,
            default = PREF_LANG_DEFAULT,
            summary = "%s",
        )
    }

    private val SharedPreferences.langPref by preferences.delegate(PREF_LANG_KEY, PREF_LANG_DEFAULT)

    // ============================= Utilities ==============================

    /**
     * Orders the video list by the resolution each entry actually carries, highest first.
     *
     * The theme's sort only moves entries whose title contains the preferred label to the front
     * and reverses the rest, so whenever an episode has no entry with that exact label - a host
     * that serves 480p and 1080p only, for instance - the lowest rendition ended up first and the
     * player opened on it. Reading the height out of the title keeps the whole ladder listed and
     * puts the best rendition on top, while the language preference keeps its priority so a user
     * who picked "English" is still shown the English uploads first.
     */
    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.videoSortPref
        val language = preferences.langPref

        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(language, true) }
                .thenByDescending { it.videoTitle.contains(quality, true) }
                .thenByDescending { videoHeight(it.videoTitle) }
                .thenByDescending { it.videoTitle },
        )
    }

    /** Returns the pixel height named in a video title, or 0 when it names none. */
    private fun videoHeight(title: String): Int {
        RESOLUTION_REGEX.find(title)?.groupValues?.getOrNull(2)?.toIntOrNull()?.let { return it }
        if (FOUR_K_REGEX.containsMatchIn(title)) return 2160
        return QUALITY_HEIGHT_REGEX.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
    }

    // The player picks its opening rendition from this list, so 1080p is offered before 720p
    // instead of the theme's 720p default; the ladder above it stays selectable.
    override val prefQualityDefault = "1080p"
    override val prefQualityValues = listOf("2160p", "1080p", "720p", "480p", "360p", "240p", "144p")

    companion object {
        private const val PREF_LANG_KEY = "preferred_language"
        private const val PREF_LANG_TITLE = "Preferred Video Language"
        private const val PREF_LANG_DEFAULT = "All Sub"
        private val PREF_LANG_VALUES = listOf(
            "All Sub", "Arabic", "English", "German", "Indonesia", "Italian",
            "Polish", "Portuguese", "Spanish", "Thai", "Turkish",
        )

        private const val DOWNLOAD_BLOCK_SELECTOR = "div.mctnx div.soraddlx"

        private val RESOLUTION_REGEX = Regex("""(\d{3,4})\s*[xX×]\s*(\d{3,4})""")
        private val QUALITY_HEIGHT_REGEX = Regex("""(?<!\d)(\d{3,4})p(?![a-zA-Z0-9])""")
        private val FOUR_K_REGEX = Regex("""(?<![0-9a-zA-Z])4[kK](?![0-9a-zA-Z])""")

        private val LANGUAGE_REGEXES = listOf(
            Regex("""(?:^|[_.\-])(?:eng|english)(?:[_.\-]|$)"""),
            Regex("""(?:^|[_.\-])(?:indo|indonesia)(?:[_.\-]|$)"""),
        )
        private const val DOWNLOAD_LINK_SELECTOR = "div.soraurlx a[href*='mediafire.com/file/']"

        private val mediaFireHeaders = okhttp3.Headers.Builder()
            .set("Referer", "https://www.mediafire.com/")
            .build()

        private val STREAMWISH_HOSTS = setOf(
            "streamwish.com",
            "streamwish.to",
            "niramirus.com",
            "medixiru.com",
            "wishfast.top",
            "seekplayer.vip",
        )

        private val VIDHIDE_HOSTS = setOf(
            "vidhide.com",
            "vidhide.pro",
            "vidhidepro.com",
            "vidhide.vip",
            "vidhidefast.com",
            "filelions.online",
            "filelions.live",
            "filelions.to",
            "filelions.sx",
            "filelions.site",
        )

        private val DOOD_HOSTS = setOf(
            "dood.to", "dood.so", "dood.ws", "dood.wf", "dood.re", "dood.la", "dood.li",
            "dood.pm", "dood.cx", "dood.sh", "dood.yt", "dood.one", "doodstream.com",
            "doodstream.co", "d000d.com", "doods.pro", "ds2play.com", "ds2video.com",
            "playmogo.com", "playmogo.xyz",
        )
    }
}

private fun Set<String>.containsHost(host: String) = any { host == it || host.endsWith(".$it") }
