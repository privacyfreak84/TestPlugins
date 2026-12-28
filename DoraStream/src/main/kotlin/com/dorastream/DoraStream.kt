package com.dorastream

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

class DoraStream : MainAPI() {
    override var mainUrl = "https://dorabash.in"
    override var name = "DoraStream"
    override val hasMainPage = true
    override var lang = "hi"
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.Cartoon)

    // All four sections, confirmed live. Pagination is the standard WP
    // pattern: page 1 has no suffix, page 2+ gets /page/N/.
    override val mainPage = mainPageOf(
        "anime-type/tv/" to "Seasons",
        "anime-type/movie/" to "Movies",
        "anime-type/specials/" to "Specials",
        "anime-type/short-movie/" to "Short Movies",
    )

    // The app gives up on a request after two minutes by default. A Cloudflare check on an old TV
    // can take longer than that, so ask for the most the app allows.
    override val getMainPageTimeoutMs = REQUEST_TIMEOUT_MS
    override val searchTimeoutMs = REQUEST_TIMEOUT_MS
    override val loadTimeoutMs = REQUEST_TIMEOUT_MS
    override val loadLinksTimeoutMs = REQUEST_TIMEOUT_MS

    val checkUrl get() = "$mainUrl/anime-type/tv/"

    private suspend fun getDocument(url: String, freshMs: Long): Document {
        CloudflareSession.noteUse()
        return Jsoup.parse(SavedPages.load(url, checkUrl, freshMs), url)
    }

    /**
     * An episode or movie page, checked to really be one. A page cut short, or something else sent
     * in its place, is fetched once more through the WebView and otherwise reported as an error,
     * so the app offers a retry instead of showing (and remembering) an empty movie.
     */
    private suspend fun getWatchPage(url: String, freshMs: Long): Document {
        val first = getDocument(url, freshMs)
        if (isWatchPage(first)) return first
        ActivityLog.add("Not an episode page (${describePage(first)}), trying the WebView")
        val second = Jsoup.parse(CloudflareHttp.load(url, checkUrl = checkUrl, direct = false), url)
        if (isWatchPage(second)) return second
        ActivityLog.add("Still not an episode page (${describePage(second)})")
        throw ErrorLoadingException("The site didn't send this page properly. Try again in a moment.")
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) {
            "$mainUrl/${request.data}"
        } else {
            "$mainUrl/${request.data}page/$page/"
        }

        val document = getDocument(url, LIST_FRESH_MS)
        val headers = posterHeaders(mainUrl)
        val home = document.select("article.anime-card").mapNotNull { it.toSearchResult(headers) }

        return newHomePageResponse(
            HomePageList(request.name, home),
            hasNext = home.isNotEmpty()
        )
    }

    // Listing cards already carry everything needed - no extra request per
    // card required (the old fork fetched each card's page again just to
    // resolve a "series" URL; that page turned out to no longer be needed).
    private fun Element.toSearchResult(headers: Map<String, String>): SearchResponse? {
        val titleAnchor = this.selectFirst("h3 a") ?: return null
        val title = titleAnchor.attr("title").ifBlank { titleAnchor.text() }.trim()
        if (title.isBlank()) return null

        val href = fixUrl(titleAnchor.attr("href"))
        val posterUrl = this.selectFirst("img")?.extractImageUrl()

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = posterUrl
            this.posterHeaders = headers
        }
    }

    // Same fallback order confirmed against the site's actual working
    // provider: data-src, then data-lazy-src, then the first URL in
    // srcset (it's a space-separated "url descriptor" pair, so take
    // everything before the first space), then finally plain src as a
    // last resort. This site does not use data-original - that was a
    // guess on my part and never matched anything here, which is why
    // images fell through to the blank placeholder in src.
    private fun Element.extractImageUrl(): String? {
        val dataSrc = this.attr("data-src")
        if (dataSrc.isNotBlank()) return finishImageUrl(dataSrc)

        val dataLazySrc = this.attr("data-lazy-src")
        if (dataLazySrc.isNotBlank()) return finishImageUrl(dataLazySrc)

        val srcsetFirst = this.attr("srcset").substringBefore(" ")
        if (srcsetFirst.isNotBlank()) return finishImageUrl(srcsetFirst)

        val src = this.attr("src")
        return finishImageUrl(src)
    }

    private fun finishImageUrl(value: String): String? {
        if (value.isBlank() || value.startsWith("data:image")) return null
        return fixUrl(value)
    }

    // Both /search/ and /?s= render zero results server-side - the actual
    // results only ever get added by client-side JS calling this endpoint
    // and injecting the returned HTML fragment into the page. Scraping the
    // raw page HTML can never find them because they're never there; the
    // theme's own performSearch() does the exact same POST this does.
    private val ajaxMapper by lazy {
        jacksonObjectMapper().configure(
            com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
            false,
        )
    }

    data class AdvancedSearchAjaxData(
        val html: String? = null,
    )

    data class AdvancedSearchAjaxResponse(
        val success: Boolean? = null,
        val data: AdvancedSearchAjaxData? = null,
    )

    override suspend fun search(query: String): List<SearchResponse> {
        val response = CloudflareHttp.load(
            url = "$mainUrl/wp-admin/admin-ajax.php",
            form = mapOf("action" to "advanced_search", "s_keyword" to query),
            checkUrl = checkUrl,
        )

        val parsed = runCatching {
            ajaxMapper.readValue<AdvancedSearchAjaxResponse>(response)
        }.onFailure {
            android.util.Log.d("DoraStreamSearch", "parse EXCEPTION: ${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull()

        val fragmentHtml = parsed?.takeIf { it.success == true }?.data?.html ?: return emptyList()
        val headers = posterHeaders(mainUrl)

        val cards = Jsoup.parse(fragmentHtml, mainUrl).select("article.anime-card")

        return cards.mapNotNull { it.toSearchResult(headers) }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = getWatchPage(url, LIST_FRESH_MS)

        val title = document.selectFirst(".anime-data h4 a")?.attr("title")
            ?: document.selectFirst("h1")?.text().orEmpty()

        // Episodes remain sourced from the watch page's complete inline list.
        val episodeElements = document.select(".episode-list-item")
        val detailsSelector =
            "div.flex.flex-wrap.justify-center.lg\\:justify-start.gap-1.lg\\:gap-2.mb-4.text-sm.font-semibold span"
        val seriesUrl = document.selectFirst(".anime-data h4 a")?.attr("href")
            ?.takeIf { it.isNotBlank() }?.let(::fixUrl)
        // The live watch page omits title metadata and episode artwork. Reuse its parent
        // series page for both, and cache that page through SavedPages.
        val needsSeriesPage = episodeElements.any { it.selectFirst("img") == null } ||
            document.select(detailsSelector).isEmpty()
        val seriesDocument = if (needsSeriesPage && seriesUrl != null) {
            loadSeriesDocument(seriesUrl)
        } else {
            null
        }
        val detailsDocument = seriesDocument ?: document

        val poster = document.selectFirst(".anime-featured img")?.extractImageUrl()
            ?: document.selectFirst("div.relative img")?.extractImageUrl()
            ?: detailsDocument.selectFirst("div.relative img")?.extractImageUrl()
            ?: detailsDocument.selectFirst("meta[property=og:image]")?.attr("content")?.let(::finishImageUrl)
        val synopsis = document.selectFirst(".anime-synopsis p")?.text()?.trim()
        val tags = document.select(".anime-metadata span").map { it.text().trim() }
            .filter { it.isNotBlank() }
        val rating = document.selectFirst(".anime-score-counts span:eq(1)")?.text()?.trim()

        val backgroundStyle = detailsDocument.selectFirst("main div.absolute")?.attr("style")
            ?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("#episode-page-detail .bg-cover")?.attr("style")
        val backgroundPoster = detailsDocument.selectFirst("main div.absolute img")?.extractImageUrl()
            ?: backgroundStyle?.let(::cssBackgroundUrl)?.let(::finishImageUrl)
            ?: detailsDocument.selectFirst("meta[property=og:image]")?.attr("content")?.let(::finishImageUrl)
        val originalDetails = detailsDocument.select(detailsSelector)
        val year = originalDetails.getOrNull(3)?.text()?.trim()?.toIntOrNull()
        val contentRating = originalDetails.getOrNull(6)?.text()?.trim()?.takeIf { it.isNotBlank() }
        val duration = parseDurationMinutes(originalDetails.getOrNull(7)?.text())

        val headers = posterHeaders(mainUrl)
        val episodePosters = seriesDocument?.let(::extractEpisodePosters).orEmpty()

        if (episodeElements.isEmpty()) {
            // No episode list => movie / special / short movie, the watch
            // page itself is the playable entry.
            return newMovieLoadResponse(title, url, TvType.AnimeMovie, url) {
                posterUrl = poster
                posterHeaders = headers
                backgroundPosterUrl = backgroundPoster
                this.year = year
                this.duration = duration
                this.contentRating = contentRating
                plot = synopsis
                this.tags = tags
                rating?.toDoubleOrNull()?.let { score = Score.from10(it) }
            }
        }

        val episodes = episodeElements.mapNotNull { ep ->
            val epUrl = fixUrl(ep.attr("href"))
            if (epUrl.isBlank()) return@mapNotNull null

            val epNum = ep.attr("data-episode-search-query").toIntOrNull()
                ?: ep.selectFirst(".episode-list-item-number")?.text()?.trim()?.toIntOrNull()
            val epTitle = ep.selectFirst(".episode-list-item-title")?.text()?.trim()

            val episodePoster = ep.selectFirst("img")?.extractImageUrl()
                ?: episodePosters[epUrl]
                ?: ep.attr("data-thumbnail").takeIf { it.isNotBlank() }?.let(::finishImageUrl)

            newEpisode(epUrl) {
                this.episode = epNum
                this.name = epTitle?.ifBlank { null }
                this.posterUrl = episodePoster
            }
        }

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            posterUrl = poster
            posterHeaders = headers
            backgroundPosterUrl = backgroundPoster
            this.year = year
            this.duration = duration
            this.contentRating = contentRating
            plot = synopsis
            this.tags = tags
            rating?.toDoubleOrNull()?.let { score = Score.from10(it) }
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    /** Gets the parent series page for artwork and metadata, using the existing page cache. */
    private suspend fun loadSeriesDocument(seriesUrl: String): Document? = try {
        getDocument(seriesUrl, LIST_FRESH_MS)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        ActivityLog.add("Could not load parent series details: ${e.javaClass.simpleName}")
        null
    }

    private fun extractEpisodePosters(seriesDocument: Document): Map<String, String> {
        val cards = seriesDocument.select("#episodeGrid a[href*='/watch/']")
            .ifEmpty { seriesDocument.select("#seasonContent a[href*='/watch/']") }
        return cards.mapNotNull { card ->
            val episodeUrl = fixUrl(card.attr("href"))
            val poster = card.selectFirst("img")?.extractImageUrl()
            if (episodeUrl.isBlank() || poster.isNullOrBlank()) null else episodeUrl to poster
        }.toMap()
    }

    private fun cssBackgroundUrl(style: String): String? =
        Regex("""url\(['"]?([^)'""]+)['"]?\)""").find(style)?.groupValues?.get(1)

    /** Converts the site's 25M or 1H 20M labels into CloudStream's minute count. */
    private fun parseDurationMinutes(value: String?): Int? {
        if (value.isNullOrBlank()) return null
        val hours = Regex("""(\d+)\s*h""", RegexOption.IGNORE_CASE)
            .find(value)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val minutes = Regex("""(\d+)\s*m""", RegexOption.IGNORE_CASE)
            .find(value)?.groupValues?.get(1)?.toIntOrNull()
        if (hours > 0 || minutes != null) return hours * 60 + (minutes ?: 0)
        return Regex("""\d+""").find(value)?.value?.toIntOrNull()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        FoundStreams.take(data)?.let { stream ->
            callback(
                newExtractorLink(name, "${stream.label} (host's player)", stream.url, ExtractorLinkType.M3U8) {
                    referer = stream.headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value.orEmpty()
                    headers = stream.headers
                }
            )
            return true
        }

        val document = getWatchPage(data, LINKS_FRESH_MS)
        prefetchNextEpisodes(document, data)
        val servers = parseServers(document)
        var results = resolveAll(servers, data, subtitleCallback, callback)

        if (results.none { it.links > 0 }) {
            // A saved page can list servers the site has replaced since.
            val newer = SavedPages.reload(data)?.let { parseServers(Jsoup.parse(it, data)) }.orEmpty()
            if (newer.isNotEmpty() && newer != servers) {
                results = resolveAll(newer, data, subtitleCallback, callback)
            }
        }

        // Always try every listed server first. If Byse's automatic extractor fails, its browser
        // can be offered as a fallback without discarding links already returned by other hosts.
        val failedByseServers = if (!isCasting && CloudflareSession.manualBysePlayer) {
            results.asSequence()
                .filter { it.links == 0 && isByseServer(it.server) }
                .map { it.server }
                .toList()
        } else {
            emptyList()
        }
        if (failedByseServers.isNotEmpty()) {
            ActivityLog.add("Byse automatic extraction returned no links; offering browser verification")
            fallbackScope.launch { SitePlayer.offerManualByse(data, failedByseServers) }
        }

        if (results.any { it.links > 0 }) return true

        val problems = results.map { it.describe() }.ifEmpty { listOf("The page lists no servers") }
        ActivityLog.add("No links for ${data.trimEnd('/').substringAfterLast('/')}: ${problems.joinToString("; ")}")
        SavedPages.expire(data, LINKS_FRESH_MS)
        if (!isCasting && failedByseServers.isEmpty()) {
            fallbackScope.launch { SitePlayer.offer(data, results.map { it.server }, problems) }
        }
        return false
    }

    private class ServerResult(val server: Server, val links: Int, val handled: Boolean) {
        fun describe() = when {
            links > 0 -> "${server.label}: $links links"
            handled -> "${server.label}: its handler found nothing"
            else -> "${server.label}: no installed extension can open ${hostOf(server.url)}"
        }
    }

    // All servers at once, so the wait is the slowest one and not the sum. Each keeps its own
    // failures to itself: one broken server must not take the working ones down with it.
    private suspend fun resolveAll(
        servers: List<Server>,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): List<ServerResult> = coroutineScope {
        servers.map { server ->
            async {
                val links = AtomicInteger()
                var handled = false
                for (address in server.candidates) {
                    try {
                        val opened = loadExtractor(address, referer, subtitleCallback) { link ->
                            links.incrementAndGet()
                            callback(rename(link, server.label))
                        }
                        handled = handled || opened
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        handled = true
                        ActivityLog.add("${server.label} failed: ${e.javaClass.simpleName} ${e.message.orEmpty()}")
                    }
                    if (links.get() > 0) break
                }
                ServerResult(server, links.get(), handled)
            }
        }.awaitAll()
    }

    private fun rename(link: ExtractorLink, label: String): ExtractorLink {
        val warning = runBlocking { withTimeoutOrNull(CODEC_CHECK_MS) { codecWarningSuffix(link) } }.orEmpty()
        @Suppress("DEPRECATION")
        return ExtractorLink(
            source = link.source,
            name = "${link.name} - $label$warning",
            url = link.url,
            referer = link.referer,
            quality = link.quality,
            headers = link.headers,
            extractorData = link.extractorData,
            type = link.type,
            audioTracks = link.audioTracks
        )
    }

    /** Has the next few episodes ready before they're wanted, while Cloudflare is still letting us in. */
    private fun prefetchNextEpisodes(document: Document, current: String) {
        val episodes = document.select(".episode-list-item").map { fixUrl(it.attr("href")) }
        val position = episodes.indexOf(current)
        if (position >= 0) SavedPages.prefetch(episodes.drop(position + 1).take(PREFETCH_EPISODES), LINKS_FRESH_MS)
    }

    /**
     * Abyss occasionally serves a track in AV1 with no H264 alternative
     * within the same manifest - fine on most phones, but a silent
     * black-screen (audio-only) failure on TV boxes lacking AV1 hardware
     * decode. Rather than guess, check the actual manifest: HLS variant
     * playlists declare their codec in the CODECS attribute
     * (av01... vs avc1...). If every variant is AV1 and none is H264,
     * flag it in the name so the user can pick a different track
     * up front instead of hitting a stuck black screen after pressing
     * play. Only applies to HLS (.m3u8); direct mp4 links aren't
     * inspected here since that would need parsing the file's binary
     * headers rather than reading a text manifest.
     */
    private suspend fun codecWarningSuffix(link: ExtractorLink): String {
        if (!link.url.contains(".m3u8", ignoreCase = true)) return ""
        val manifest = runCatching {
            app.get(link.url, referer = link.referer.ifBlank { null }, headers = link.headers).text
        }.getOrNull() ?: return ""
        val hasAv1 = manifest.contains("av01", ignoreCase = true)
        val hasH264 = manifest.contains("avc1", ignoreCase = true) ||
                manifest.contains("h264", ignoreCase = true)
        return if (hasAv1 && !hasH264) " [AV1 - may not play on some TVs]" else ""
    }

    // Outlives loadLinks, which has to return before the app closes its player.
    private val fallbackScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private companion object {
        const val REQUEST_TIMEOUT_MS = 480_000L
        const val LIST_FRESH_MS = 3 * SavedPages.HOUR_MS
        const val LINKS_FRESH_MS = 24 * SavedPages.HOUR_MS
        const val PREFETCH_EPISODES = 5
        const val CODEC_CHECK_MS = 8_000L
    }
}
