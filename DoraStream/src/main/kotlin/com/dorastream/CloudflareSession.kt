package com.dorastream

import android.app.UiModeManager
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.webkit.CookieManager

internal fun isTelevision(context: Context): Boolean =
    (context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)
        ?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION

/** The Cloudflare cookies and User-Agent from the last passed check, plus the user's settings. */
object CloudflareSession {
    private const val PREFS = "dorastream_cf"
    private const val KEY_COOKIES = "cookies"
    private const val KEY_UA = "user_agent"
    private const val KEY_WINDOW = "window_enabled"
    private const val KEY_EARLY = "early_check"
    private const val KEY_LAST_USED = "last_used"
    private const val KEY_LAST_DURATION = "last_duration"
    private const val KEY_SITE_PLAYER = "always_site_player"
    private const val KEY_MANUAL_BYSE_PLAYER = "manual_byse_player"
    private const val KEY_AUTO_TICK = "auto_tick"
    private const val KEY_NEEDED_PERSON = "needed_person"
    private const val KEY_DIRECT_REFUSED = "direct_refused"
    private const val DIRECT_RETRY_MS = 7 * 24 * 3_600_000L
    private const val RECENT_MS = 3 * 24 * 3_600_000L

    private val COOKIE_NAMES = listOf("cf_clearance", "__cf_bm", "_cfuvid", "__cflb", "__cfruid")

    private var prefs: SharedPreferences? = null

    @Volatile
    var cookies: String = ""
        private set

    @Volatile
    var userAgent: String = ""
        private set

    /** When off, a blocked request fails with a message instead of opening the check window. */
    var windowEnabled: Boolean
        get() = prefs?.getBoolean(KEY_WINDOW, true) ?: true
        set(value) {
            prefs?.edit()?.putBoolean(KEY_WINDOW, value)?.apply()
        }

    /** Start the check when the app opens. On by default on TVs, where it takes minutes. */
    var earlyCheck: Boolean
        get() = prefs?.getBoolean(KEY_EARLY, isTv) ?: false
        set(value) {
            prefs?.edit()?.putBoolean(KEY_EARLY, value)?.apply()
        }

    /** How long the last passed check took, or 0. */
    var lastDurationMs: Long
        get() = prefs?.getLong(KEY_LAST_DURATION, 0L) ?: 0L
        set(value) {
            prefs?.edit()?.putLong(KEY_LAST_DURATION, value)?.apply()
        }

    /** Open the host's own player without asking when no server gives a link. */
    var alwaysUseSitePlayer: Boolean
        get() = prefs?.getBoolean(KEY_SITE_PLAYER, false) ?: false
        set(value) {
            prefs?.edit()?.putBoolean(KEY_SITE_PLAYER, value)?.apply()
        }

    /** Open Byse in its real WebView so the user can complete its own human-verification step. */
    var manualBysePlayer: Boolean
        get() = prefs?.getBoolean(KEY_MANUAL_BYSE_PLAYER, false) ?: false
        set(value) {
            prefs?.edit()?.putBoolean(KEY_MANUAL_BYSE_PLAYER, value)?.apply()
        }

    /** Automatically press the Cloudflare checkbox when it appears in the existing check window. */
    var autoTick: Boolean
        get() = prefs?.getBoolean(KEY_AUTO_TICK, true) ?: true
        set(value) {
            prefs?.edit()?.putBoolean(KEY_AUTO_TICK, value)?.apply()
        }

    /** Whether someone had to tap something in the last passed check. */
    var neededPerson: Boolean
        get() = prefs?.getBoolean(KEY_NEEDED_PERSON, true) ?: true
        set(value) {
            prefs?.edit()?.putBoolean(KEY_NEEDED_PERSON, value)?.apply()
        }

    /**
     * True when Cloudflare lets the WebView in but refuses the app's own requests with the same
     * cookies. Remembered, because finding out again costs another check.
     */
    var directRefused: Boolean
        get() = System.currentTimeMillis() - (prefs?.getLong(KEY_DIRECT_REFUSED, 0L) ?: 0L) < DIRECT_RETRY_MS
        set(value) {
            prefs?.edit()?.putLong(KEY_DIRECT_REFUSED, if (value) System.currentTimeMillis() else 0L)?.apply()
        }

    val usedRecently: Boolean
        get() = System.currentTimeMillis() - (prefs?.getLong(KEY_LAST_USED, 0L) ?: 0L) < RECENT_MS

    private var isTv = false

    fun noteUse() {
        prefs?.edit()?.putLong(KEY_LAST_USED, System.currentTimeMillis())?.apply()
    }

    fun init(context: Context) {
        isTv = isTelevision(context)
        val stored = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = stored
        cookies = stored.getString(KEY_COOKIES, null).orEmpty()
        userAgent = stored.getString(KEY_UA, null).orEmpty()
    }

    fun save(newCookies: String, newUserAgent: String) {
        cookies = newCookies
        userAgent = newUserAgent
        prefs?.edit()?.putString(KEY_COOKIES, newCookies)?.putString(KEY_UA, newUserAgent)?.apply()
    }

    /**
     * Puts the clearance cookie back if it is gone from the WebView. All extensions share one cookie
     * store: the app's own Cloudflare helper empties it completely, and DoraBash deletes this site's
     * cookies, so without this every use of another extension would cost us a new check.
     */
    fun restoreToWebView(siteUrl: String) {
        runCatching {
            val manager = CookieManager.getInstance()
            if ("cf_clearance=" in manager.getCookie(siteUrl).orEmpty()) return
            val saved = cookies.split(";").map { it.trim() }.firstOrNull { it.startsWith("cf_clearance=") } ?: return
            manager.setCookie(siteUrl, "$saved; Domain=.${hostOf(siteUrl)}; Path=/; Secure; HttpOnly; Max-Age=31536000")
            manager.flush()
            ActivityLog.add("Put back the Cloudflare cookie another extension had removed")
        }
    }

    /** Forgets the session here and in the WebView, so the next check starts clean. */
    fun clear(siteUrl: String) {
        save("", "")
        runCatching {
            val host = hostOf(siteUrl)
            val manager = CookieManager.getInstance()
            COOKIE_NAMES.forEach { name ->
                val expired = "$name=; Max-Age=0; Path=/"
                manager.setCookie(siteUrl, expired)
                manager.setCookie(siteUrl, "$expired; Domain=.$host")
            }
            manager.flush()
        }
    }
}
