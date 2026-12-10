package eu.kanade.tachiyomi.animeextension.en.pornhub

import androidx.preference.PreferenceScreen
import aniyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.utils.AnimeHttpLegacySource
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import kotlinx.serialization.json.Json
import okhttp3.Cookie
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class Pornhub :
    AnimeHttpLegacySource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override val client: OkHttpClient by lazy {
        super.client.newBuilder()
            .retryOnConnectionFailure(true)
            .addInterceptor { chain ->
                val request = chain.request()
                val response = chain.proceed(request)
                val path = request.url.encodedPath
                val isSearchOrListing = path.contains("/search") ||
                    path.endsWith("/videos") ||
                    path.endsWith("/videos/public") ||
                    path == "/video" ||
                    path == "/transgender" ||
                    path == "/gay/video"
                if (response.code == 404 && isSearchOrListing) {
                    // Pornhub answers 404 for a search with no results, or past the last page.
                    response.newBuilder()
                        .code(200)
                        .message("OK")
                        .build()
                } else {
                    response
                }
            }
            .build()
    }

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    private val jsonHelper = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")
        .add("Cookie", "accessAgeDisclaimerPH=1; hasVisited=1; age_verified=1; platform=pc")

    // ============================= Popular Videos =============================

    override fun popularAnimeRequest(page: Int): Request = if (page == 1) {
        GET("$baseUrl/", headers)
    } else {
        GET("$baseUrl/video?o=ht&page=$page", headers)
    }

    override fun popularAnimeParse(response: Response): AnimesPage {
        val document = response.asJsoup()

        val recommendedSection = document.select(
            "div#recommendedVideosBox li.pcVideoListItem, " +
                "ul#recommendedVideos li, " +
                "div.recommendedVideos li, " +
                "section.recommendedVideos li, " +
                "div.videoSectionWrapper:has(h2:matches((?i)recommended)) ul.videos li, " +
                "#frontPage ul.videos li",
        )

        val elements = if (recommendedSection.isNotEmpty()) {
            recommendedSection
        } else {
            document.select(VIDEO_CARD_SELECTOR)
        }

        return AnimesPage(parseVideoCards(elements), hasNextPage(document))
    }

    // ============================= Latest Updates =============================

    override fun latestUpdatesRequest(page: Int): Request = GET("$baseUrl/video?o=mr&page=$page", headers)

    override fun latestUpdatesParse(response: Response): AnimesPage {
        val document = response.asJsoup()

        // Drop the static recommended blocks on /video?o=mr so only the listing stays.
        document.select(
            "div#recommendedVideosBox, " +
                "div.recommendedVideos, " +
                "section.recommendedVideos, " +
                "div.videoSectionWrapper:has(h2:matches((?i)recommended)), " +
                "div.featured-video",
        ).remove()

        return AnimesPage(parseVideoCards(document.select(VIDEO_CARD_SELECTOR)), hasNextPage(document))
    }

    private fun parseVideoCards(elements: Iterable<Element>): List<SAnime> = elements.mapNotNull { element ->
        val linkElement = element.selectFirst("a[href*=/view_video.php]")
            ?: element.selectFirst("a[href*=\"viewkey=\"]")
            ?: return@mapNotNull null

        val imageElement = element.selectFirst("img")

        val titleLink = element.selectFirst(
            ".vidTitleWrapper a[href*=/view_video.php], " +
                ".vidTitleWrapper a[href*=\"viewkey=\"], " +
                "span.title a[href*=/view_video.php], " +
                "span.title a[href*=\"viewkey=\"], " +
                "a.thumbnailTitle[href*=/view_video.php], " +
                "a.thumbnailTitle[href*=\"viewkey=\"], " +
                ".vidTitleWrapper a, " +
                "span.title a, " +
                "a.thumbnailTitle",
        )

        val videoTitleAttrLink = element.selectFirst(
            "a[href*=/view_video.php][title], a[href*=\"viewkey=\"][title]",
        )

        val title = titleLink?.attr("title")?.takeIf { it.isNotBlank() }
            ?: titleLink?.text()?.takeIf { it.isNotBlank() }
            ?: videoTitleAttrLink?.attr("title")?.takeIf { it.isNotBlank() }
            ?: imageElement?.attr("alt")?.takeIf { it.isNotBlank() }
            ?: imageElement?.attr("title")?.takeIf { it.isNotBlank() }
            ?: linkElement.attr("title").takeIf { it.isNotBlank() }
            ?: linkElement.text().takeIf { it.isNotBlank() }
            ?: return@mapNotNull null

        SAnime.create().apply {
            setUrlWithoutDomain(linkElement.absUrl("href"))
            this.title = title.trim()
            thumbnail_url = imageElement?.let(::extractListingThumbnail)
        }
    }.distinctBy { it.url }

    private fun hasNextPage(document: Document): Boolean = document.selectFirst(NEXT_PAGE_SELECTOR) != null

    // ============================= Search =============================

    override fun searchAnimeRequest(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): Request {
        val filterData = PornhubFilters.getFilterData(filters)
        val trimmedQuery = query.trim()
        val isExplicitUserSearch = filterData.username.isNotBlank() ||
            (filterData.searchType in listOf("user", "model", "pornstar", "channel") && trimmedQuery.isNotBlank()) ||
            trimmedQuery.startsWith("user:", ignoreCase = true) ||
            trimmedQuery.startsWith("model:", ignoreCase = true) ||
            trimmedQuery.startsWith("pornstar:", ignoreCase = true) ||
            trimmedQuery.startsWith("channel:", ignoreCase = true)

        if (isExplicitUserSearch) {
            val rawUsername = when {
                filterData.username.isNotBlank() -> filterData.username
                trimmedQuery.contains(':') -> trimmedQuery.substringAfter(':').trim()
                else -> trimmedQuery
            }
            val username = rawUsername.trim().lowercase().replace(' ', '-')

            val targetType = when {
                trimmedQuery.startsWith("model:", ignoreCase = true) -> "model"
                trimmedQuery.startsWith("pornstar:", ignoreCase = true) -> "pornstar"
                trimmedQuery.startsWith("channel:", ignoreCase = true) -> "channel"
                trimmedQuery.startsWith("user:", ignoreCase = true) -> "user"
                filterData.searchType != "video" -> filterData.searchType
                else -> "user"
            }

            val subPath = when (targetType) {
                "model" -> "model/$username/videos"
                "pornstar" -> "pornstar/$username/videos"
                "channel" -> "channels/$username/videos"
                else -> if (filterData.userSection == "public") "users/$username/videos/public" else "users/$username/videos"
            }

            val url = "$baseUrl/$subPath".toHttpUrl().newBuilder().apply {
                addQueryParameter("page", page.toString())
                if (filterData.userSort.isNotBlank()) {
                    addQueryParameter("o", filterData.userSort)
                }
            }.build()

            return GET(url, headers)
        }

        // Standard keyword search or filtered catalogue browsing.
        val sanitizedQuery = trimmedQuery
            .replace(Regex("[/?#]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        val url = if (sanitizedQuery.isNotBlank()) {
            val searchPath = if (filterData.orientation == "gay") "$baseUrl/gay/video/search" else "$baseUrl/video/search"
            searchPath.toHttpUrl().newBuilder().apply {
                addQueryParameter("search", sanitizedQuery)
                addQueryParameter("page", page.toString())
                if (filterData.sort in setOf("mr", "mv", "tr", "lg")) {
                    addQueryParameter("o", filterData.sort)
                }
                if (filterData.production in setOf("professional", "homemade")) {
                    addQueryParameter("p", filterData.production)
                }
                if (filterData.quality.isNotBlank()) {
                    addQueryParameter("hd", "1")
                }
            }.build()
        } else {
            val baseCatalog = when (filterData.orientation) {
                "gay" -> "$baseUrl/gay/video"
                "transgender" -> "$baseUrl/transgender"
                else -> "$baseUrl/video"
            }
            baseCatalog.toHttpUrl().newBuilder().apply {
                addQueryParameter("page", page.toString())
                if (filterData.categoryId.isNotBlank()) addQueryParameter("c", filterData.categoryId)
                if (filterData.sort.isNotBlank()) addQueryParameter("o", filterData.sort)
                if (filterData.production in setOf("professional", "homemade")) {
                    addQueryParameter("p", filterData.production)
                }
                if (filterData.quality.isNotBlank()) addQueryParameter("hd", "1")
            }.build()
        }

        return GET(url, headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val document = response.asJsoup()

        if (document.title().contains("No results found", ignoreCase = true) ||
            document.title().contains("Page Not Found", ignoreCase = true) ||
            document.selectFirst("h1.searchPageTitle:matches((?i)no results)") != null ||
            document.selectFirst("div.noResults") != null
        ) {
            return AnimesPage(emptyList(), false)
        }

        val searchElements = document.select(
            "ul#videoSearchResult li.pcVideoListItem[data-video-vkey], " +
                "ul#videoSearchResult li[data-video-id][data-video-vkey], " +
                "ul#videoSearchResult li.videoBox, " +
                "#searchVideos li[data-video-vkey], " +
                "div.searchPageVideos li.pcVideoListItem",
        )

        val elements = if (searchElements.isNotEmpty()) {
            searchElements
        } else {
            document.select(VIDEO_CARD_SELECTOR)
        }

        return AnimesPage(parseVideoCards(elements), hasNextPage(document))
    }

    // ============================= Details =============================

    override fun animeDetailsRequest(anime: SAnime): Request = GET(if (anime.url.startsWith("http")) anime.url else "$baseUrl${anime.url}", headers)

    override fun animeDetailsParse(response: Response): SAnime {
        val document = response.asJsoup()
        val flashvars = parseFlashvars(document)
        val title = extractTitle(document, flashvars)
        val uploader = extractUploader(document)
        val views = document.selectFirst("div.ratingInfo div.views span.count, span.views .count")
            ?.text()
            .orEmpty()
        val rating = document.selectFirst("span.percent")?.text().orEmpty()

        return SAnime.create().apply {
            initialized = true
            setUrlWithoutDomain(response.request.url.toString())
            this.title = title
            author = uploader
            artist = uploader
            thumbnail_url = extractDetailThumbnail(document, flashvars)
            genre = extractCategories(document)?.joinToString()
            description = buildString {
                if (!uploader.isNullOrBlank()) {
                    append("Uploader: ").append(uploader).append("\n")
                }
                if (views.isNotEmpty()) {
                    append("Views: ").append(views).append("\n")
                }
                if (rating.isNotEmpty()) {
                    append("Rating: ").append(rating).append("\n")
                }
            }
            status = SAnime.COMPLETED
        }
    }

    // ============================= Episodes =============================

    override fun episodeListRequest(anime: SAnime): Request = animeDetailsRequest(anime)

    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.asJsoup()
        return listOf(
            SEpisode.create().apply {
                setUrlWithoutDomain(response.request.url.toString())
                name = "Play Video"
                episode_number = 1f
                date_upload = extractPublishedDate(document)
            },
        )
    }

    // ============================= Video Streams =============================

    override fun videoListRequest(episode: SEpisode): Request = GET(if (episode.url.startsWith("http")) episode.url else "$baseUrl${episode.url}", headers)

    override fun videoListParse(response: Response): List<Video> {
        val document = response.asJsoup()
        val flashvars = parseFlashvars(document)

        val formatPref = preferences.getString(PREF_FORMAT_KEY, PREF_FORMAT_DEFAULT) ?: PREF_FORMAT_DEFAULT

        val remoteVideos = extractRemoteMediaVideos(flashvars, response)
        val directVideos = extractDirectVideos(document)
        val mp4Videos = (remoteVideos + directVideos).distinctBy { it.videoUrl }

        val hlsVideos = if (formatPref == "mp4_only") emptyList() else extractHlsVideos(flashvars)
        val expandedHlsVideos = if (formatPref == "mp4_only") emptyList() else extractExpandedHlsVideos(flashvars)
        val allHlsVideos = (expandedHlsVideos + hlsVideos).distinctBy { it.videoUrl }

        val selected = when (formatPref) {
            "mp4_only" -> if (mp4Videos.isNotEmpty()) mp4Videos else allHlsVideos
            "hls_only" -> allHlsVideos
            else -> mp4Videos + allHlsVideos
        }

        return selected
            .distinctBy { it.videoUrl }
            .sortedWith(
                compareByDescending<Video> { it.videoTitle.contains("MP4", ignoreCase = true) }
                    .thenByDescending { videoResolution(it) ?: 0 },
            )
    }

    private fun extractRemoteMediaVideos(flashvars: Flashvars?, pageResponse: Response): List<Video> {
        val mediaEndpoint = flashvars
            ?.mediaDefinitions
            .orEmpty()
            .firstOrNull { definition ->
                definition.format.equals("mp4", ignoreCase = true) &&
                    definition.videoUrl?.contains("/video/get_media") == true
            }
            ?.videoUrl
            ?: return emptyList()

        return runCatching {
            val endpointUrl = mediaEndpoint.toHttpUrl()
            val requestHeaders = headers.newBuilder().apply {
                val sessionCookies = buildList {
                    addAll(runCatching { Cookie.parseAll(endpointUrl, pageResponse.headers) }.getOrDefault(emptyList()))
                    addAll(client.cookieJar.loadForRequest(endpointUrl))
                }
                    .filter { it.value.isNotEmpty() }
                    .distinctBy { it.name }

                if (sessionCookies.isNotEmpty()) {
                    set("Cookie", sessionCookies.joinToString("; ") { "${it.name}=${it.value}" })
                }
            }.build()

            client.newCall(GET(mediaEndpoint, requestHeaders)).execute().use { mediaResponse ->
                if (!mediaResponse.isSuccessful) return@use emptyList()

                mediaResponse
                    .parseAs<List<MediaDefinition>>(jsonHelper)
                    .mapNotNull { definition ->
                        val url = definition.videoUrl?.takeIf { it.startsWith("http") }?.replace("&amp;", "&")
                            ?: return@mapNotNull null
                        if (!url.substringBefore('?').endsWith(".mp4", ignoreCase = true)) return@mapNotNull null

                        val resolution = definition.qualityInt
                            ?: RESOLUTION_REGEX.find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()
                            ?: return@mapNotNull null

                        Video(
                            videoUrl = url,
                            videoTitle = "${resolution}p (MP4)",
                            headers = headers.newBuilder()
                                .set("Referer", "$baseUrl/")
                                .build(),
                        )
                    }
            }
        }.getOrDefault(emptyList())
    }

    private fun extractHlsVideos(flashvars: Flashvars?): List<Video> = flashvars
        ?.mediaDefinitions
        .orEmpty()
        .mapNotNull { definition ->
            val url = definition.videoUrl?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val isHls = definition.format.equals("hls", ignoreCase = true) || url.contains(".m3u8", ignoreCase = true)
            if (!isHls) return@mapNotNull null

            val resolution = definition.qualityInt
                ?: RESOLUTION_REGEX.find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()

            Video(
                videoUrl = url,
                videoTitle = if (resolution != null) "${resolution}p (HLS)" else "HLS",
                headers = headers,
            )
        }

    private fun extractExpandedHlsVideos(flashvars: Flashvars?): List<Video> {
        val masterHlsUrls = flashvars?.mediaDefinitions.orEmpty()
            .filter { definition ->
                val url = definition.videoUrl.orEmpty()
                (definition.format.equals("hls", ignoreCase = true) || url.contains(".m3u8", ignoreCase = true)) &&
                    !url.contains("/video/get_media")
            }
            .mapNotNull { it.videoUrl }
            .distinct()

        return masterHlsUrls.flatMap { url ->
            runCatching {
                playlistUtils.extractFromHls(
                    playlistUrl = url,
                    referer = "$baseUrl/",
                    videoNameGen = { quality -> "$quality (HLS)" },
                )
            }.getOrDefault(emptyList())
        }
    }

    private fun extractDirectVideos(document: Document): List<Video> {
        val metaUrls = document
            .select("meta[property=og:video], meta[property=og:video:url], meta[property=og:video:secure_url], meta[name=twitter:player:stream]")
            .map { it.attr("content").trim() }

        val tagUrls = document
            .select("video source[src*=.mp4], video[src*=.mp4]")
            .map { it.attr("abs:src").ifEmpty { it.attr("src") }.trim() }

        val mp4Headers = headers.newBuilder()
            .set("Referer", "$baseUrl/")
            .build()

        return (metaUrls + tagUrls)
            .filter { url -> url.isNotEmpty() && url.substringBefore('?').endsWith(".mp4", ignoreCase = true) }
            .map { it.replace("&amp;", "&") }
            .distinct()
            .map { url ->
                val resolution = RESOLUTION_REGEX.find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()
                Video(
                    videoUrl = url,
                    videoTitle = if (resolution != null) "${resolution}p (MP4)" else "Direct MP4",
                    headers = mp4Headers,
                )
            }
    }

    private fun videoResolution(video: Video): Int? = Regex("""(\d+)p""", RegexOption.IGNORE_CASE)
        .find(video.videoTitle)
        ?.groupValues?.getOrNull(1)
        ?.toIntOrNull()
        ?: RESOLUTION_REGEX.find(video.videoUrl)?.groupValues?.getOrNull(1)?.toIntOrNull()

    private fun parseFlashvars(document: Document): Flashvars? = document.select("script")
        .asSequence()
        .mapNotNull { script -> FLASHVARS_REGEX.find(script.data())?.groupValues?.getOrNull(1) }
        .mapNotNull { jsonString -> runCatching { jsonString.parseAs<Flashvars>(jsonHelper) }.getOrNull() }
        .firstOrNull()

    private fun extractTitle(document: Document, flashvars: Flashvars?): String = document.selectFirst("h1.title span.inlineFree, h1.title, .video-wrapper h1")?.text()
        ?: flashvars?.videoTitle
        ?: document.selectFirst("meta[property=og:title]")?.attr("content")
        ?: "Pornhub Video"

    private fun extractUploader(document: Document): String? {
        val jsonLd = document.selectFirst("script[type=application/ld+json]")?.data().orEmpty()
        return JSON_LD_AUTHOR_REGEX.find(jsonLd)?.groupValues?.getOrNull(1)
            ?: document.selectFirst("div.userInfo a.usernameWrap, a.bolded[href*=/users/], a.bolded[href*=/model/]")?.text()
    }

    private fun extractCategories(document: Document): List<String>? {
        val fromDom = document.select("div.categoriesWrapper a[href*=/video?c=], div.tagsWrapper a.item")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (fromDom.isNotEmpty()) return fromDom

        val script = document.select("script").asSequence()
            .map { it.data() }
            .firstOrNull { it.contains("categories_in_video") } ?: return null

        val categories = CATEGORIES_REGEX.find(script)?.groupValues?.getOrNull(1) ?: return null
        return categories.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    private fun extractPublishedDate(document: Document): Long {
        val script = document.select("script").asSequence()
            .map { it.data() }
            .firstOrNull { it.contains("video_date_published") } ?: return 0L

        return PUBLISHED_DATE_FORMAT.tryParse(PUBLISHED_DATE_REGEX.find(script)?.groupValues?.getOrNull(1))
    }

    private fun extractListingThumbnail(image: Element): String? {
        stableThumbnailUrl(image.attr("data-path"))?.let { return it }

        return image.attr("abs:data-image")
            .ifEmpty { image.attr("abs:data-mediumthumb") }
            .ifEmpty { image.attr("abs:data-thumb_url") }
            .ifEmpty { image.attr("abs:data-src") }
            .ifEmpty { image.attr("abs:src") }
            .takeIf { it.isNotEmpty() && !it.startsWith("data:") && !it.contains("blank.gif") }
    }

    private fun stableThumbnailUrl(dataPath: String?): String? {
        if (dataPath.isNullOrBlank()) return null

        val normalized = dataPath.replace("{index}", "0")
        val absoluteUrl = when {
            normalized.startsWith("https://") -> normalized
            normalized.startsWith("//") -> "https:$normalized"
            normalized.startsWith("/") -> "$IMAGE_BASE_URL$normalized"
            else -> return null
        }

        val parsedUrl = absoluteUrl.toHttpUrlOrNull() ?: return null
        if (parsedUrl.host != IMAGE_HOST) return null

        val sourcePath = parsedUrl.encodedPath.substringBefore("/plain/")
        if (!STABLE_IMAGE_PATH_REGEX.matches(sourcePath)) return null

        return parsedUrl
            .newBuilder()
            .encodedPath(sourcePath)
            .query(null)
            .fragment(null)
            .build()
            .toString()
    }

    private fun extractDetailThumbnail(document: Document, flashvars: Flashvars?): String? = document.selectFirst("meta[name=twitter:image]")?.attr("content")?.takeIf { it.isNotEmpty() }
        ?: document.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotEmpty() }
        ?: flashvars?.imageUrl

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        PornhubFilters.SearchTypeFilter(),
        PornhubFilters.UsernameFilter(),
        AnimeFilter.Separator(),
        PornhubFilters.UserSortFilter(),
        PornhubFilters.UserSectionFilter(),
        AnimeFilter.Separator(),
        PornhubFilters.SortFilter(),
        PornhubFilters.OrientationFilter(),
        PornhubFilters.ProductionFilter(),
        PornhubFilters.DurationFilter(),
        PornhubFilters.QualityFilter(),
        PornhubFilters.DynamicCategoryFilter(PornhubFilters.DEFAULT_CATEGORIES),
    )

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_FORMAT_KEY,
            default = PREF_FORMAT_DEFAULT,
            title = "Preferred Stream Format",
            summary = "%s",
            entries = listOf("MP4 Only (Recommended for stability)", "All Streams (MP4 + HLS)", "HLS Only"),
            entryValues = listOf("mp4_only", "all", "hls_only"),
        )
    }

    private companion object {
        private const val IMAGE_BASE_URL = "https://ei.phncdn.com"
        private const val IMAGE_HOST = "ei.phncdn.com"

        private const val PREF_FORMAT_KEY = "preferred_stream_format"
        private const val PREF_FORMAT_DEFAULT = "mp4_only"

        private const val VIDEO_CARD_SELECTOR = "li.pcVideoListItem[data-video-vkey], " +
            "li[data-video-id][data-video-vkey], li.pcVideoListItem, li.videoBox, li.js-popvideoblock, " +
            "ul#videoSearchResult li, #searchVideos li"

        private const val NEXT_PAGE_SELECTOR = "div.page_next a[href], li.page_next a[href], a.page_next[href], " +
            "a.next[href], ul.pagination li.next a, a[rel=next], .paginationWrapper .next a"

        private val FLASHVARS_REGEX = Regex(
            """var\s+flashvars_\d+\s*=\s*(\{.*?\});""",
            RegexOption.DOT_MATCHES_ALL,
        )
        private val CATEGORIES_REGEX = Regex(
            """['"]categories_in_video['"]\s*:\s*['"]([^'"]+)['"]""",
        )
        private val PUBLISHED_DATE_REGEX = Regex(
            """['"]video_date_published['"]\s*:\s*['"](\d{8})['"]""",
        )
        private val JSON_LD_AUTHOR_REGEX = Regex(
            """"author"\s*:\s*"([^"]+)"""",
        )
        private val RESOLUTION_REGEX = Regex(
            """(?:^|[^0-9])(2160|1440|1080|720|480|360|240)[pP]?""",
            RegexOption.IGNORE_CASE,
        )
        private val STABLE_IMAGE_PATH_REGEX = Regex(
            """.*\.(?:jpe?g|png|webp)$""",
            RegexOption.IGNORE_CASE,
        )
        private val PUBLISHED_DATE_FORMAT = SimpleDateFormat("yyyyMMdd", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
    }
}
