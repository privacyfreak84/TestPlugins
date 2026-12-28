package com.dorastream

import android.util.Base64
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/** One entry of an episode page's SUB / DUB list. */
data class Server(val label: String, val url: String) {
    /**
     * Addresses to try, best first. Handlers are found by comparing the start of the address, so a
     * host that moves to a subdomain (abyssplayer.com became player.abyssplayer.com) stops matching
     * and is skipped without a word. The same page is also served from the main domain.
     */
    val candidates: List<String>
        get() {
            val host = hostOf(url)
            val parts = host.split(".")
            if (parts.size < 3) return listOf(url)
            val main = url.replaceFirst(host, parts.takeLast(2).joinToString("."))
            return if (host.endsWith(".abyssplayer.com")) listOf(main, url) else listOf(url, main)
        }
}

/**
 * Reads the servers from an episode page. Normally each is `base64(label):base64(address)`, but an
 * address may also be a whole iframe tag or not encoded, and failing all that there is still the
 * player already on the page.
 */
fun parseServers(document: Document): List<Server> {
    val listed = document.select("[data-embed-id]").mapNotNull { element ->
        val parts = element.attr("data-embed-id").trim().split(":", limit = 2)
        // As it stands first: Android's decoder skips what isn't Base64 instead of rejecting it, so
        // a plain address would "decode" into nonsense.
        val url = parts.getOrNull(1)?.let { toAddress(it) ?: decode(it)?.let(::toAddress) } ?: return@mapNotNull null
        val label = decode(parts[0]).orEmpty().ifBlank { element.text() }.trim()
        Server(label.ifEmpty { hostOf(url) }, url)
    }
    val found = listed.ifEmpty {
        document.select(".episode-player-box iframe, .episode-player iframe").mapNotNull { frame ->
            toAddress(frame.playerSource())?.let { Server(hostOf(it), it) }
        }
    }
    return found.distinctBy { it.url }
}

private fun Element.playerSource() = attr("src").ifBlank { attr("data-src") }

private fun toAddress(value: String): String? {
    val source = Regex("""<iframe[^>]+src=["']([^"']+)""", RegexOption.IGNORE_CASE)
        .find(value)?.groupValues?.get(1) ?: value.trim()
    val full = if (source.startsWith("//")) "https:$source" else source
    return full.takeIf { it.startsWith("http://") || it.startsWith("https://") }
}

private fun decode(value: String): String? =
    runCatching { String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8) }.getOrNull()

/** Recognises Byse servers from their assigned embed host or the decoded server label. */
fun isByseServer(server: Server): Boolean {
    val host = hostOf(server.url).lowercase().removePrefix("www.")
    val knownHosts = setOf(
        "byse.sx",
        "bysevepoin.com",
        "bysesayeveum.com",
        "byseraguci.com",
        "mfw09.org",
    )
    return server.label.contains("byse", ignoreCase = true) ||
        knownHosts.any { host == it || host.endsWith(".$it") }
}

/** True for an episode or movie page that arrived whole, including one with no servers yet. */
fun isWatchPage(document: Document): Boolean =
    document.selectFirst(".anime-data h4 a, [data-embed-id], .episode-list-item") != null

/** What arrived, short enough for [ActivityLog]. */
fun describePage(document: Document): String {
    val text = document.title().ifBlank { document.text() }.take(60)
    return "${document.html().length} characters, \"$text\""
}
