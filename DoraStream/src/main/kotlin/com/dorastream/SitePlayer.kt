package com.dorastream

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
import java.io.ByteArrayInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Plays an episode in the video host's own player, the way a browser would. That covers hosts no
 * installed extension can open, and hosts that want a person to press a button first.
 */
@SuppressLint("SetJavaScriptEnabled")
class SitePlayer(
    activity: Activity,
    private val episodeUrl: String,
    servers: List<Server>,
) : PointerDialog(activity) {
    // Hosts that open on their own come first: the episode page around the others is slow on a TV.
    private val servers = servers.sortedBy { needsEpisodePage(it) }
    private var current = 0
    private val webView = WebView(activity)
    private lateinit var bar: View
    private lateinit var status: TextView
    private lateinit var normalPlayer: View
    private var found: FoundStream? = null
    private var userAgent = ""
    private var custom: View? = null
    private var alive = true

    // Also read from a background thread.
    @Volatile
    private var startedAt = 0L
    private var progress = 0
    private var errorsLogged = 0

    // Read from a background thread.
    @Volatile
    private var pageHost = ""

    private val server: Server? get() = servers.getOrNull(current)
    private val onEpisodePage: Boolean get() = server?.let(::needsEpisodePage) ?: true

    private val hideControls = Runnable {
        bar.visibility = View.GONE
        showPointer(false)
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!alive) return
            if (onEpisodePage) {
                server?.let { webView.evaluateJavascript(SitePlayerScripts.selectServer(it.url), null) }
                webView.evaluateJavascript(SitePlayerScripts.FILL_SCREEN, null)
            }
            showStatus()
            root.postDelayed(this, TICK_MS)
        }
    }

    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityPaused(a: Activity) {
            if (a === activity) webView.onPause()
        }

        override fun onActivityResumed(a: Activity) {
            if (a === activity) webView.onResume()
        }

        override fun onActivityDestroyed(a: Activity) {
            if (a === activity) close()
        }

        override fun onActivityCreated(a: Activity, state: Bundle?) = Unit
        override fun onActivityStarted(a: Activity) = Unit
        override fun onActivityStopped(a: Activity) = Unit
        override fun onActivitySaveInstanceState(a: Activity, state: Bundle) = Unit
    }

    override fun buildContent() {
        window?.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            // The check was passed with this User-Agent, and its cookies only count together with it.
            if (CloudflareSession.userAgent.isNotEmpty()) userAgentString = CloudflareSession.userAgent
        }
        // The player runs in a frame from another address. Without this its cookies are dropped,
        // its requests fail, and all that is left of it is an empty black page.
        userAgent = webView.settings.userAgentString.orEmpty()
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.setBackgroundColor(Color.BLACK)
        webView.webViewClient = Client()
        webView.webChromeClient = Chrome()
        root.addView(webView, FrameLayout.LayoutParams(match, match))

        status = label("", 13f, Color.WHITE)
        bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setBackgroundColor(0xB0000000.toInt())
            addView(status, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            normalPlayer = button("Normal player") { useNormalPlayer() }.apply { visibility = View.GONE }
            addView(normalPlayer)
            if (servers.size > 1) addView(button("Other server") { open((current + 1) % servers.size) })
            addView(button("Reload") { open(current) })
            addView(button("Close") { cancel() })
        }
        root.addView(bar, FrameLayout.LayoutParams(match, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        activity.application.registerActivityLifecycleCallbacks(lifecycle)
        setOnDismissListener { release() }
        open(0)
        root.postDelayed(tick, TICK_MS)
    }

    private fun open(index: Int) {
        current = index
        startedAt = SystemClock.elapsedRealtime()
        progress = 0
        errorsLogged = 0
        found = null
        normalPlayer.visibility = View.GONE
        val chosen = server
        val target = if (chosen == null || onEpisodePage) episodeUrl else chosen.url
        pageHost = hostOf(target)
        ActivityLog.add("Site player: opening ${chosen?.label ?: "the episode page"} at $pageHost")
        if (target == episodeUrl) CloudflareSession.restoreToWebView(episodeUrl)
        webView.loadUrl(target, mapOf("Referer" to episodeUrl))
        onRemoteUsed()
        showStatus()
    }

    private fun showStatus() {
        val name = server?.label ?: "episode page"
        val seconds = (SystemClock.elapsedRealtime() - startedAt) / 1000
        val hint = if (isTv) "Put the pointer on the play button and press OK. Back closes." else "Tap the play button."
        status.text = if (found != null) {
            "$name: video found. \"Normal player\" plays it in CloudStream instead."
        } else if (progress < 100) {
            "$name: loading $progress% (${seconds}s)"
        } else {
            "$name: $hint"
        }
    }

    /** Remembers the first playlist, which lists every quality and language; later ones are parts of it. */
    private fun onPlaylist(url: String, sent: Map<String, String>) {
        if (!alive || found != null) return
        val headers = sent.filterKeys { it.equals("Referer", true) || it.equals("Origin", true) }.toMutableMap()
        headers["User-Agent"] = userAgent
        CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }?.let { headers["Cookie"] = it }
        found = FoundStream(server?.label ?: "site", url, headers)
        ActivityLog.add("Site player: found the stream at ${hostOf(url)}")
        normalPlayer.visibility = View.VISIBLE
        showStatus()
        onRemoteUsed()
    }

    private fun useNormalPlayer() {
        FoundStreams.put(episodeUrl, found ?: return)
        close()
        val text = "Ready. Press play on this episode again."
        Toast.makeText(activity.applicationContext, text, Toast.LENGTH_LONG).show()
    }

    // The controls stay up while anything is loading, so a slow start never looks like a dead one.
    override fun onRemoteUsed() {
        bar.visibility = View.VISIBLE
        root.removeCallbacks(hideControls)
        if (progress >= 100) root.postDelayed(hideControls, CONTROLS_MS)
    }

    override fun scrollPage(pixels: Int) = Unit

    private fun release() {
        if (!alive) return
        alive = false
        activity.application.unregisterActivityLifecycleCallbacks(lifecycle)
        root.removeCallbacks(tick)
        root.removeCallbacks(hideControls)
        root.removeView(webView)
        runCatching { webView.destroy() }
    }

    private fun logProblem(message: String) {
        if (errorsLogged++ < MAX_ERRORS) ActivityLog.add("Site player: ${message.take(160)}")
    }

    private inner class Client : WebViewClient() {
        // Ads try to send the whole window elsewhere. The player itself lives in a frame.
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val target = request ?: return true
            return target.isForMainFrame && !isSameSite(target.url.host.orEmpty(), pageHost)
        }

        // On the episode page only the player matters. The host's own files are never touched.
        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            val uri = request?.url ?: return null
            val host = uri.host.orEmpty()
            if (FoundStreams.isPlaylist(uri.path)) {
                val opened = startedAt
                val headers = request.requestHeaders.orEmpty()
                root.post { if (opened == startedAt) onPlaylist(uri.toString(), headers) }
            }
            val decoration = isSameSite(host, hostOf(episodeUrl)) && uri.path.orEmpty().startsWith("/wp-content/uploads/") ||
                isSameSite(host, "gravatar.com")
            if (request.isForMainFrame || !decoration) return null
            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
        }

        override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
            if (request?.isForMainFrame == true) logProblem("page failed to load: ${error?.description}")
        }

        override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, response: WebResourceResponse?) {
            val uri = request?.url ?: return
            val isApi = "/api/" in uri.path.orEmpty()
            if (request.isForMainFrame || isApi) logProblem("error ${response?.statusCode} from ${uri.host}${uri.path}")
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            ActivityLog.add("Site player: the system ran out of memory")
            close()
            return true
        }
    }

    private inner class Chrome : WebChromeClient() {
        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            val justFinished = newProgress >= 100 && progress < 100
            progress = newProgress
            showStatus()
            if (justFinished) {
                val seconds = (SystemClock.elapsedRealtime() - startedAt) / 1000
                ActivityLog.add("Site player: page loaded in ${seconds}s")
                onRemoteUsed()
            }
        }

        override fun onConsoleMessage(message: ConsoleMessage?): Boolean {
            if (message?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) logProblem(message.message().orEmpty())
            return true
        }

        // Lets the player's own full-screen button work.
        override fun onShowCustomView(view: View, callback: CustomViewCallback?) {
            onHideCustomView()
            custom = view
            val match = ViewGroup.LayoutParams.MATCH_PARENT
            root.addView(view, 1, FrameLayout.LayoutParams(match, match))
        }

        override fun onHideCustomView() {
            custom?.let { root.removeView(it) }
            custom = null
        }
    }

    companion object {
        private const val TICK_MS = 1_000L
        private const val CONTROLS_MS = 6_000L
        private const val MAX_ERRORS = 4

        /** Long enough for the app to have closed its own player after finding no links. */
        private const val SETTLE_MS = 1_500L

        /** Abyss refuses to open outside the page it belongs to. */
        private fun needsEpisodePage(server: Server) = isSameSite(hostOf(server.url), "abyssplayer.com")

        /**
         * Offers the player after every server failed. Not while a video is on screen: the app also
         * looks up the next episode's links in the background, and that must stay quiet.
         */
        suspend fun offer(
            episodeUrl: String,
            servers: List<Server>,
            problems: List<String>,
        ) = withContext(Dispatchers.Main) {
            delay(SETTLE_MS)
            val activity = CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed } ?: return@withContext
            if (isPlayerOpen(activity)) return@withContext
            val play = { SitePlayer(activity, episodeUrl, servers).show() }
            if (CloudflareSession.alwaysUseSitePlayer) {
                play()
                return@withContext
            }
            AlertDialog.Builder(activity)
                .setTitle("No server gave a playable link")
                .setMessage(problems.joinToString("\n") + "\n\nPlay it in the video host's own player instead?")
                .setPositiveButton("Play") { _, _ -> play() }
                .setNeutralButton("Always do this") { _, _ ->
                    CloudflareSession.alwaysUseSitePlayer = true
                    play()
                }
                .setNegativeButton("Cancel", null)
                .show()
            Unit
        }

        /**
         * Opens only the failed Byse embed in a real WebView, where the person can complete its
         * checkbox challenge. The existing playlist capture then hands the stream to CloudStream.
         */
        suspend fun offerManualByse(
            episodeUrl: String,
            servers: List<Server>,
        ) = withContext(Dispatchers.Main) {
            delay(SETTLE_MS)
            val activity = CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed }
                ?: return@withContext
            if (isPlayerOpen(activity)) return@withContext

            AlertDialog.Builder(activity)
                .setTitle("Byse needs browser verification")
                .setMessage(
                    "Open Byse in its own player, complete the human-verification checkbox, and press Play. " +
                        "When DoraStream detects the video stream, tap Normal player to send it back to CloudStream."
                )
                .setPositiveButton("Open Byse") { _, _ ->
                    SitePlayer(activity, episodeUrl, servers).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
            Unit
        }

        private fun isPlayerOpen(activity: Activity): Boolean {
            @SuppressLint("DiscouragedApi")
            val id = activity.resources.getIdentifier("player_view", "id", activity.packageName)
            return id != 0 && activity.findViewById<View>(id)?.isShown == true
        }
    }
}

object SitePlayerScripts {
    /** Stretches the page's player over everything else. Safe to repeat; it returns early when done. */
    val FILL_SCREEN = """
        (function () {
          var frame = document.querySelector('.episode-player-box iframe, .episode-player iframe');
          if (!frame) return 'waiting';
          if (frame.getAttribute('data-dorastream') === '1') return 'done';
          for (var e = frame.parentElement; e && e !== document.documentElement; e = e.parentElement) {
            e.style.setProperty('transform', 'none', 'important');
            e.style.setProperty('filter', 'none', 'important');
            e.style.setProperty('contain', 'none', 'important');
            e.style.setProperty('overflow', 'visible', 'important');
            e.style.setProperty('z-index', '2147483647', 'important');
          }
          frame.style.cssText = 'position:fixed !important; left:0 !important; top:0 !important;' +
            'width:100% !important; height:100% !important; max-width:none !important; max-height:none !important;' +
            'border:0 !important; margin:0 !important; background:#000 !important; z-index:2147483647 !important;';
          document.documentElement.style.setProperty('overflow', 'hidden', 'important');
          frame.setAttribute('data-dorastream', '1');
          return 'filled';
        })()
    """.trimIndent()

    /** Points the page's player at [url]. Done directly, so it doesn't depend on the site's scripts. */
    fun selectServer(url: String): String = """
        (function (url) {
          var frame = document.querySelector('.episode-player-box iframe, .episode-player iframe');
          if (!frame) return 'waiting';
          if (frame.getAttribute('data-dorastream-url') === url) return 'done';
          frame.setAttribute('data-dorastream-url', url);
          if (frame.src !== url) frame.src = url;
          return 'selected';
        })(${JSONObject.quote(url)})
    """.trimIndent()
}
