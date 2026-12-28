package com.dorastream

import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.app
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import okhttp3.Response

class CfResponse(val code: Int, val body: String, private val mitigated: String) {
    /**
     * True only for a response that is itself a Cloudflare challenge. The status or header has to
     * say so first, because normal pages here also carry Cloudflare script tags.
     */
    val isChallenge: Boolean
        get() {
            if (mitigated.equals("challenge", ignoreCase = true)) return true
            if (code != 403 && code != 503) return false
            val head = body.take(6000).lowercase()
            return CHALLENGE_MARKS.any { it in head }
        }

    /** Turned away, with or without a check to pass. The WebView may still be let in. */
    val isRefused: Boolean get() = isChallenge || code == 403 || code == 429 || code == 503

    val isPage: Boolean get() = code in 200..299 && !isChallenge

    private companion object {
        val CHALLENGE_MARKS = listOf(
            "<title>just a moment", "_cf_chl_opt", "id=\"challenge-form\"",
            "cf-browser-verification", "checking your browser before accessing",
        )
    }
}

internal fun hostOf(url: String): String =
    runCatching { URI(url).host }.getOrNull().orEmpty().removePrefix("www.")

internal fun isSameSite(host: String, site: String): Boolean =
    site.isNotEmpty() && (host == site || host.endsWith(".$site"))

internal fun encodeForm(form: Map<String, String>): String = form.entries.joinToString("&") { (key, value) ->
    URLEncoder.encode(key, "UTF-8") + "=" + URLEncoder.encode(value, "UTF-8")
}

/** Joins two Cookie headers. Where both have a name, [fresh] wins: sending both confuses the server. */
internal fun mergeCookies(existing: String, fresh: String): String {
    val merged = LinkedHashMap<String, String>()
    (existing.split(";") + fresh.split(";")).map { it.trim() }.filter { it.isNotEmpty() }
        .forEach { merged[it.substringBefore("=")] = it }
    return merged.values.joinToString("; ")
}

/** Adds the saved Cloudflare session to a request. Does nothing until a check has been passed. */
object CloudflareSessionInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val cookies = CloudflareSession.cookies
        if (cookies.isEmpty()) return chain.proceed(original)

        val request = original.newBuilder()
            .removeHeader("X-Requested-With")
            .header("Cookie", mergeCookies(original.header("Cookie").orEmpty(), cookies))
        if (CloudflareSession.userAgent.isNotEmpty()) request.header("User-Agent", CloudflareSession.userAgent)
        return chain.proceed(request.build())
    }
}

/** Headers for posters, which the app loads separately from our own requests. */
fun posterHeaders(siteUrl: String): Map<String, String> = buildMap {
    put("referer", "$siteUrl/")
    if (CloudflareSession.userAgent.isNotEmpty()) put("User-Agent", CloudflareSession.userAgent)
    if (CloudflareSession.cookies.isNotEmpty()) put("Cookie", CloudflareSession.cookies)
}

/** Loads pages from a site behind Cloudflare. */
object CloudflareHttp {
    private const val QUICK_TIMEOUT_MS = 15_000L

    /**
     * @param checkUrl the page to run the check on. Passing it covers the whole site, so this can
     * be a plain list instead of an episode page with a video player in it.
     * @param direct false to go straight to the WebView, when the direct answer was no use.
     * @throws ErrorLoadingException if the check isn't passed, never asking for more than one, or
     * if the site answers with an error instead of a page.
     */
    suspend fun load(
        url: String,
        form: Map<String, String>? = null,
        checkUrl: String,
        direct: Boolean = true,
    ): String {
        if (direct && !CloudflareSession.directRefused) {
            val answer = loadDirect(url, form)
            if (!answer.isRefused) return pageOrError(url, answer)
        }

        while (true) {
            val justChecked = CloudflareSolver.ensureReady(checkUrl)
            if (direct && !CloudflareSession.directRefused) {
                val answer = loadDirect(url, form)
                if (!answer.isRefused) return pageOrError(url, answer)
                ActivityLog.add("Cloudflare refuses the app itself, so pages now load through the WebView")
                CloudflareSession.directRefused = true
            }
            val viaPage = CloudflareSolver.request(url, form?.let(::encodeForm))
            if (viaPage?.code == 0) throw ErrorLoadingException("Couldn't reach the site. Check the connection.")
            if (viaPage != null && !viaPage.isChallenge) return pageOrError(url, viaPage)

            val reason = if (viaPage == null) "the page stopped answering" else "Cloudflare asked again"
            ActivityLog.add("Could not load ${url.substringAfter("//").substringAfter("/")}: $reason")
            CloudflareSolver.discard()
            // A check that was passed a moment ago and didn't help won't help a second time either.
            if (justChecked) throw ErrorLoadingException("Cloudflare is still blocking this page.")
        }
    }

    /** An error page must never pass for the real thing: it would show up as an empty movie. */
    private fun pageOrError(url: String, answer: CfResponse): String {
        if (answer.isPage) return answer.body
        ActivityLog.add("Error ${answer.code} for ${url.substringAfter("//").substringAfter("/")}")
        throw ErrorLoadingException("The site answered with error ${answer.code}. Try again in a moment.")
    }

    /** If the site is blocking us, gets a check under way before anyone needs it. */
    suspend fun prepare(checkUrl: String) {
        val blocked = CloudflareSession.directRefused || try {
            loadDirect(checkUrl, null).isRefused
        } catch (_: IOException) {
            false
        }
        if (blocked) CloudflareSolver.startEarly(checkUrl)
    }

    /** Like [load], but returns null instead of ever starting a check. */
    suspend fun loadWithoutCheck(url: String): String? = withTimeoutOrNull(QUICK_TIMEOUT_MS) {
        try {
            val response = if (CloudflareSession.directRefused) CloudflareSolver.request(url, null) else loadDirect(url, null)
            response?.takeIf { it.isPage }?.body
        } catch (_: IOException) {
            null
        }
    }

    private suspend fun loadDirect(url: String, form: Map<String, String>?): CfResponse {
        val response = if (form == null) {
            app.get(url, interceptor = CloudflareSessionInterceptor)
        } else {
            app.post(url, data = form, interceptor = CloudflareSessionInterceptor)
        }
        return CfResponse(response.code, response.text, response.headers["cf-mitigated"].orEmpty())
    }
}
