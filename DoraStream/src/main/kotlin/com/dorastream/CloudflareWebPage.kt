package com.dorastream

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.graphics.Color
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import java.io.ByteArrayInputStream
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * One WebView, used for the whole life of a session: it starts out hidden, moves into the check
 * window only if Cloudflare wants the person, and afterwards goes back to being hidden so it can
 * fetch pages. Moving it instead of making a new one means the check is never restarted.
 *
 * Main thread only.
 */
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
class CloudflareWebPage(private val activity: Activity, private val siteHost: String) {
    val webView = WebView(activity)

    /** False once the WebView was destroyed, its renderer died, or its Activity went away. */
    var alive = true
        private set

    /** True once the real site has loaded; from then on it only runs requests. */
    var ready = false
        private set

    private var nextRequestId = 0
    private var parking: ViewGroup? = null

    // Only destruction ends the page. A pause must not: TVs pause the Activity for all sorts of
    // reasons (screensaver, input switch, system pop-ups) and the check has to survive that.
    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityDestroyed(a: Activity) {
            if (a === activity) destroy()
        }

        override fun onActivityCreated(a: Activity, state: Bundle?) = Unit
        override fun onActivityStarted(a: Activity) = Unit
        override fun onActivityResumed(a: Activity) = Unit
        override fun onActivityPaused(a: Activity) = Unit
        override fun onActivityStopped(a: Activity) = Unit
        override fun onActivitySaveInstanceState(a: Activity, state: Bundle) = Unit
    }

    init {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            userAgentString = userAgentString.replace("; wv", "")
        }
        webView.setBackgroundColor(Color.WHITE)
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.webViewClient = Client()
        activity.application.registerActivityLifecycleCallbacks(lifecycle)
    }

    val userAgent: String get() = webView.settings.userAgentString.orEmpty()

    /** Major Chrome version of this device's WebView, or null if it cannot be read. */
    val engineVersion: Int?
        get() = Regex("Chrome/(\\d+)").find(userAgent)?.groupValues?.get(1)?.toIntOrNull()

    fun load(url: String) {
        ready = false
        CloudflareSession.restoreToWebView(url)
        webView.loadUrl(url)
    }

    /** Keeps the WebView attached, so the page keeps running, without being seen or focused. */
    fun hide() {
        if (!alive) return
        val root = activity.window?.decorView as? ViewGroup ?: return
        detach()
        val density = activity.resources.displayMetrics.density
        val holder = object : FrameLayout(activity) {
            override fun dispatchTouchEvent(ev: MotionEvent?) = false
        }.apply {
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        holder.addView(webView, FrameLayout.LayoutParams((360 * density).toInt(), (640 * density).toInt()))
        root.addView(holder, 0, ViewGroup.LayoutParams(1, 1))
        parking = holder
    }

    fun moveTo(container: ViewGroup) {
        detach()
        container.addView(
            webView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
    }

    private fun detach() {
        (webView.parent as? ViewGroup)?.removeView(webView)
        parking?.let { (it.parent as? ViewGroup)?.removeView(it) }
        parking = null
    }

    suspend fun probe(): PageState = CloudflarePageScripts.parseProbe(evaluate(CloudflarePageScripts.PROBE))

    fun markReady() {
        ready = true
        // The document is all we need; don't make a TV finish loading the rest of the page.
        webView.stopLoading()
    }

    /** Loads [url] from inside the page. Null if the page never answered. */
    suspend fun request(url: String, form: String?): CfResponse? {
        val id = nextRequestId++
        CloudflareSession.restoreToWebView(url)
        val urlLiteral = JSONObject.quote(url)
        evaluate(CloudflarePageScripts.startRequest(id, urlLiteral, form?.let { JSONObject.quote(it) }))
        return withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
            var result: CfResponse? = null
            while (alive && result == null) {
                delay(REQUEST_POLL_MS)
                result = parseResult(evaluate(CloudflarePageScripts.readResult(id), RESULT_TIMEOUT_MS))
            }
            result
        }.also { evaluate(CloudflarePageScripts.forgetResult(id)) }
    }

    private fun parseResult(raw: String?): CfResponse? {
        if (raw == null || raw == "null") return null
        return runCatching {
            val json = JSONObject(raw)
            CfResponse(json.getInt("status"), json.getString("body"), json.optString("mitigated"))
        }.getOrNull()
    }

    /** Null if the page is gone or too busy to answer, so a hung page can't hang the caller. */
    private suspend fun evaluate(script: String, timeoutMs: Long = EVALUATE_TIMEOUT_MS): String? {
        if (!alive) return null
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                webView.evaluateJavascript(script) { if (cont.isActive) cont.resume(it) }
            }
        }
    }

    fun destroy() {
        if (!alive) return
        alive = false
        ready = false
        activity.application.unregisterActivityLifecycleCallbacks(lifecycle)
        detach()
        runCatching { webView.destroy() }
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val host = request?.url?.host ?: return true
            return ready || !isNeeded(host)
        }

        // Runs on a background thread. The check needs the site and Cloudflare; ads, trackers and
        // posters only slow it down, which is what makes it crawl on a TV.
        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            val uri = request?.url ?: return null
            val host = uri.host ?: return null
            if (request.isForMainFrame) return null
            val isPoster = uri.path.orEmpty().startsWith("/wp-content/uploads/")
            return if (isNeeded(host) && !isPoster) null else emptyResponse()
        }

        // Low-memory devices kill the WebView's process. Unhandled, that takes the app with it.
        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            ActivityLog.add("The system closed the Cloudflare page to free memory")
            destroy()
            return true
        }

        private fun isNeeded(host: String) =
            isSameSite(host, siteHost) || isSameSite(host, "cloudflare.com")

        private fun emptyResponse() =
            WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
    }

    private companion object {
        const val EVALUATE_TIMEOUT_MS = 5_000L
        const val RESULT_TIMEOUT_MS = 20_000L
        const val REQUEST_TIMEOUT_MS = 60_000L
        const val REQUEST_POLL_MS = 150L
    }
}
