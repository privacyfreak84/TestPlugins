package com.dorastream

import android.app.Activity
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.ErrorLoadingException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Gets a WebView past Cloudflare and keeps it around to fetch pages.
 *
 * The check loads hidden first, which is enough when Cloudflare lets the browser straight in.
 * If it asks for the person, or is simply slow, the same page is shown in [CloudflareDialog].
 * Nothing here ticks the box: that is always left to the person.
 */
object CloudflareSolver {
    private const val POLL_MS = 500L

    /** Once the check is clearly slow, looking less often leaves the device more time to finish it. */
    private const val SLOW_POLL_MS = 1_500L

    /** How long a check stays hidden before its window opens. */
    private const val HIDDEN_MS = 6_000L

    /** The same, where the last check passed without anyone's help and so needs no window. */
    private const val HIDDEN_LONG_MS = 120_000L

    /**
     * An old TV can need three minutes just to get as far as showing the checkbox. Closing before
     * that throws the work away and starts it over, so the window is only a backstop.
     */
    private const val WINDOW_MS = 15 * 60_000L

    /** How long an early check may run before anyone has asked for the site. */
    private const val EARLY_MS = 6 * 60_000L

    /** After a cancelled or failed check, other blocked requests fail quietly for this long. */
    private const val COOLDOWN_MS = 30_000L

    /**
     * How long an unused WebView is kept. As long as it lives, pages load without any check, so it
     * goes early only if the system runs short of memory.
     */
    private const val IDLE_MS = 60 * 60_000L
    private const val MARKER = "DoraStreamCloudflareCheck"

    // Checks belong to this scope, not to the request that happened to start them: the app cancels
    // requests freely, and that must neither close the window nor strand the others waiting on it.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // Everything below is only touched on the main thread.
    private var page: CloudflareWebPage? = null
    private var running: Deferred<Unit>? = null
    private var idleTimer: Job? = null
    private var quietUntil = 0L

    /** False while a check runs only as a head start, in which case it must stay out of sight. */
    private var wanted = false

    private val memoryWatch = object : ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) {
            val urgent = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE
            if (urgent) giveBackMemory()
        }

        @Deprecated("Deprecated in Java")
        override fun onLowMemory() = giveBackMemory()
        override fun onConfigurationChanged(newConfig: Configuration) = Unit
    }
    private var watchingMemory = false

    /**
     * Returns once a WebView is on the real site: true if that took a check, false if one was ready.
     * Throws [ErrorLoadingException] if the check isn't passed.
     */
    suspend fun ensureReady(url: String, startedByUser: Boolean = false): Boolean {
        val check = withContext(Dispatchers.Main) {
            if (page?.let { it.alive && it.ready } == true) return@withContext null
            wanted = true
            running?.takeIf { it.isActive } ?: run {
                if (!startedByUser && SystemClock.elapsedRealtime() < quietUntil) {
                    throw ErrorLoadingException("Cloudflare check was not completed. Retry in a moment.")
                }
                start(url, startedByUser)
            }
        }
        check?.await()
        return check != null
    }

    /**
     * Starts a check nobody is waiting for yet. It stays hidden, even if it needs the person, until
     * [ensureReady] is called; by then most of the slow part is done.
     */
    suspend fun startEarly(url: String) = withContext(Dispatchers.Main) {
        val busy = running?.isActive == true || page?.let { it.alive && it.ready } == true
        if (!busy) {
            wanted = false
            start(url, startedByUser = false)
        }
        Unit
    }

    private fun start(url: String, startedByUser: Boolean): Deferred<Unit> =
        scope.async { check(url, startedByUser) }.also { running = it }

    /** Fetches through the WebView. Null means the page is gone or stopped answering. */
    suspend fun request(url: String, form: String?): CfResponse? = withContext(Dispatchers.Main) {
        val current = page?.takeIf { it.alive && it.ready } ?: return@withContext null
        idleTimer?.cancel()
        try {
            // Reading a big page can stall an old TV once. Ask again before giving up on the page.
            current.request(url, form) ?: if (current.alive) current.request(url, form) else null
        } finally {
            startIdleTimer()
        }
    }

    suspend fun discard() = withContext(Dispatchers.Main) { dropPage() }

    private suspend fun check(url: String, startedByUser: Boolean) {
        val activity = currentActivity()
            ?: throw ErrorLoadingException("Cloudflare check needs the app to be open.")
        waitForOtherInstance(activity)
        dropPage()
        if (!watchingMemory) {
            activity.application.registerComponentCallbacks(memoryWatch)
            watchingMemory = true
        }
        ActivityLog.add(if (wanted) "Cloudflare check started" else "Cloudflare check started early, hidden")

        val marker = View(activity).apply { tag = MARKER; visibility = View.GONE }
        val root = activity.window.decorView as ViewGroup
        var window: CloudflareDialog? = null
        val passedAlone = CloudflareSession.lastDurationMs > 0 && !CloudflareSession.neededPerson
        val patience = when {
            startedByUser || !passedAlone -> HIDDEN_MS
            else -> (CloudflareSession.lastDurationMs * 3 / 2).coerceIn(HIDDEN_MS, HIDDEN_LONG_MS)
        }
        var told = false
        try {
            root.addView(marker, 0, ViewGroup.LayoutParams(0, 0))
            val current = CloudflareWebPage(activity, hostOf(url)).also { page = it }
            current.hide()
            current.load(url)

            val started = SystemClock.elapsedRealtime()
            var shownAt = 0L
            while (true) {
                val running = SystemClock.elapsedRealtime() - started
                delay(if (running < 2 * HIDDEN_MS) POLL_MS else SLOW_POLL_MS)
                if (window?.cancelled == true) throw ErrorLoadingException("Cloudflare check was cancelled.")
                if (!current.alive) throw ErrorLoadingException("The Cloudflare page was closed by the system.")

                val state = current.probe()
                if (state == PageState.SITE) break

                val now = SystemClock.elapsedRealtime()
                val shown = window
                if (!wanted) {
                    if (now - started > EARLY_MS) throw ErrorLoadingException("Nobody needed the Cloudflare check.")
                } else if (shown == null) {
                    val askPerson = state == PageState.NEEDS_USER || state == PageState.BLOCKED
                    if (!askPerson && now - started < patience) {
                        if (!told && now - started > HIDDEN_MS) {
                            told = true
                            val text = "Cloudflare is checking this device. Loading continues by itself."
                            Toast.makeText(activity.applicationContext, text, Toast.LENGTH_LONG).show()
                        }
                        continue
                    }
                    if (!startedByUser && !CloudflareSession.windowEnabled) {
                        throw ErrorLoadingException("Cloudflare check needed. Open DoraStream's settings to run it.")
                    }
                    window = CloudflareDialog(activity, current).also { it.show() }
                    shownAt = now
                    window.update(state, now - started)
                } else {
                    if (now - shownAt > WINDOW_MS) throw ErrorLoadingException("Cloudflare check timed out.")
                    shown.update(state, now - started)
                }
            }

            current.markReady()
            CloudflareSession.lastDurationMs = SystemClock.elapsedRealtime() - started
            CloudflareSession.neededPerson = window?.touched == true
            ActivityLog.add("Cloudflare check passed in ${CloudflareSession.lastDurationMs / 1000}s")
            CookieManager.getInstance().flush()
            CloudflareSession.save(CookieManager.getInstance().getCookie(url).orEmpty(), current.userAgent)
            quietUntil = 0L
            current.hide()
            startIdleTimer()
        } catch (e: Throwable) {
            ActivityLog.add("Cloudflare check ended: ${e.message ?: e.javaClass.simpleName}")
            if (wanted) quietUntil = SystemClock.elapsedRealtime() + COOLDOWN_MS
            dropPage()
            throw e
        } finally {
            wanted = false
            window?.close()
            root.removeView(marker)
        }
    }

    private fun startIdleTimer() {
        idleTimer?.cancel()
        idleTimer = scope.launch {
            delay(IDLE_MS)
            dropPage()
        }
    }

    private fun giveBackMemory() {
        scope.launch {
            if (running?.isActive == true || page == null) return@launch
            ActivityLog.add("Closed the Cloudflare page, the device is short of memory")
            dropPage()
        }
    }

    private fun dropPage() {
        idleTimer?.cancel()
        page?.destroy()
        page = null
    }

    private suspend fun currentActivity(): Activity? {
        repeat(20) {
            CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed }?.let { return it }
            delay(250)
        }
        return null
    }

    /**
     * Some TV builds load the plugin twice, each copy with its own [CloudflareSolver]. The marker
     * view is how one copy sees that the other is already checking. Cookies are shared, so the
     * second copy usually gets straight through afterwards.
     */
    private suspend fun waitForOtherInstance(activity: Activity) {
        val deadline = SystemClock.elapsedRealtime() + HIDDEN_MS + WINDOW_MS
        while (activity.window.decorView.findViewWithTag<View>(MARKER) != null &&
            SystemClock.elapsedRealtime() < deadline
        ) {
            delay(POLL_MS)
        }
    }
}
