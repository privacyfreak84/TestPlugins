package com.dorastream

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.lagradost.cloudstream3.CommonActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Plays an episode with the site's own player, the way a browser would. Slower to start than a
 * normal link and it has the site's ads, but it works whenever the site itself does, no matter
 * which video host the site moves to or what the host changes.
 */
@SuppressLint("SetJavaScriptEnabled")
class SitePlayer(activity: Activity, private val episodeUrl: String) : PointerDialog(activity) {
    private val webView = WebView(activity)
    private lateinit var bar: View
    private var custom: View? = null
    private var alive = true
    private val siteHost = hostOf(episodeUrl)

    private val hideControls = Runnable {
        bar.visibility = View.GONE
        showPointer(false)
    }

    private val fillLoop = object : Runnable {
        override fun run() {
            if (!alive) return
            webView.evaluateJavascript(SitePlayerScripts.FILL_SCREEN, null)
            root.postDelayed(this, FILL_EVERY_MS)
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
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            // The check was passed with this User-Agent, and its cookies only count together with it.
            if (CloudflareSession.userAgent.isNotEmpty()) userAgentString = CloudflareSession.userAgent
        }
        webView.setBackgroundColor(Color.BLACK)
        webView.webViewClient = Client()
        webView.webChromeClient = Chrome()
        root.addView(webView, FrameLayout.LayoutParams(match, match))

        bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setBackgroundColor(0xB0000000.toInt())
            val text = if (isTv) "Arrows move the pointer, OK taps, Back closes" else "Playing from the site"
            addView(label(text, 13f, Color.LTGRAY), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(button("Other server") { webView.evaluateJavascript(SitePlayerScripts.NEXT_SERVER, null) })
            addView(button("Close") { cancel() })
        }
        root.addView(bar, FrameLayout.LayoutParams(match, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        activity.application.registerActivityLifecycleCallbacks(lifecycle)
        setOnDismissListener { release() }
        CloudflareSession.restoreToWebView(episodeUrl)
        webView.loadUrl(episodeUrl)
        root.postDelayed(fillLoop, FILL_EVERY_MS)
        if (isTv) root.postDelayed(hideControls, CONTROLS_MS)
    }

    override fun onRemoteUsed() {
        bar.visibility = View.VISIBLE
        root.removeCallbacks(hideControls)
        root.postDelayed(hideControls, CONTROLS_MS)
    }

    override fun scrollPage(pixels: Int) = Unit

    private fun release() {
        if (!alive) return
        alive = false
        activity.application.unregisterActivityLifecycleCallbacks(lifecycle)
        root.removeCallbacks(fillLoop)
        root.removeCallbacks(hideControls)
        root.removeView(webView)
        runCatching { webView.destroy() }
    }

    private inner class Client : WebViewClient() {
        // Ads try to send the whole window elsewhere. The player itself lives in a frame.
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val target = request ?: return true
            return target.isForMainFrame && !isSameSite(target.url.host.orEmpty(), siteHost)
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            ActivityLog.add("Site player: the system ran out of memory")
            close()
            return true
        }
    }

    /** Lets the player's own full-screen button work. */
    private inner class Chrome : WebChromeClient() {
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
        private const val FILL_EVERY_MS = 1_500L
        private const val CONTROLS_MS = 6_000L

        /** Long enough for the app to have closed its own player after finding no links. */
        private const val SETTLE_MS = 1_500L

        /**
         * Offers the site's player after every server failed. Not while a video is on screen: the
         * app also looks up the next episode's links in the background, and that must stay quiet.
         */
        suspend fun offer(episodeUrl: String, problems: List<String>) = withContext(Dispatchers.Main) {
            delay(SETTLE_MS)
            val activity = CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed } ?: return@withContext
            if (isPlayerOpen(activity)) return@withContext
            AlertDialog.Builder(activity)
                .setTitle("No server gave a playable link")
                .setMessage(problems.joinToString("\n") + "\n\nPlay it with the site's own player instead?")
                .setPositiveButton("Play") { _, _ -> SitePlayer(activity, episodeUrl).show() }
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

    val NEXT_SERVER = """
        (function () {
          var all = document.querySelectorAll('[data-embed-id]');
          if (!all.length) return 0;
          var current = 0;
          for (var i = 0; i < all.length; i++) if (/(^|\s)active(\s|$)/.test(all[i].className)) current = i;
          all[(current + 1) % all.length].click();
          return all.length;
        })()
    """.trimIndent()
}
