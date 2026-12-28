package com.dorastream

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.webkit.WebSettings
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.ui.player.CS3IPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Byse puts every dub in one stream, and opening the player's track switcher to choose one freezes
 * playback on some TVs. This sets the app's own preferred audio language, which the player applies
 * by itself whenever a stream has it. It is an app-wide setting, so other extensions follow it too.
 */
object AudioLanguage {
    private const val PREFS = "DoraStreamByse"
    private const val KEY_LANG = "PREFERRED_AUDIO_LANG"
    private const val KEY_APPLIED = "APPLIED_TO_PLAYER"

    val OPTIONS = listOf("" to "No preference", "hi" to "Hindi", "ta" to "Tamil", "te" to "Telugu")

    private var prefs: SharedPreferences? = null

    val current: String get() = prefs?.getString(KEY_LANG, "").orEmpty()

    fun init(context: Context) {
        val stored = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = stored
        // Version 1 saved the choice but never managed to pass it to the player. Carry it over
        // once, and not again, so a later choice made in the player itself is left alone.
        if (current.isNotEmpty() && !stored.getBoolean(KEY_APPLIED, false)) select(current)
    }

    fun select(language: String): Boolean {
        prefs?.edit()?.putString(KEY_LANG, language)?.putBoolean(KEY_APPLIED, true)?.apply()
        // The player is part of the app, not of its extension API, so an older app may lack this.
        return try {
            CS3IPlayer.preferredAudioTrackLanguage = language.ifEmpty { null }
            true
        } catch (_: Throwable) {
            false
        }
    }
}

/** Plain system dialogs, because they work with a TV remote as they are. */
object DoraStreamSettings {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun show(context: Context, site: DoraStream) {
        val activity = findActivity(context) ?: return
        val language = AudioLanguage.OPTIONS.firstOrNull { it.first == AudioLanguage.current }?.second ?: "No preference"
        val window = if (CloudflareSession.windowEnabled) "on" else "off"
        val actions = listOf<Pair<String, () -> Unit>>(
            "Audio language: $language" to { chooseLanguage(activity) },
            "Run Cloudflare check now" to { runCheck(activity, site) },
            "Auto-tick Cloudflare verification: ${if (CloudflareSession.autoTick) "on" else "off"}" to {
                CloudflareSession.autoTick = !CloudflareSession.autoTick
                show(activity, site)
            },
            "Open Cloudflare check when needed: $window" to {
                CloudflareSession.windowEnabled = !CloudflareSession.windowEnabled
                show(activity, site)
            },
            "Start the check when the app opens: ${if (CloudflareSession.earlyCheck) "on" else "off"}" to {
                CloudflareSession.earlyCheck = !CloudflareSession.earlyCheck
                show(activity, site)
            },
            "When no server works: ${if (CloudflareSession.alwaysUseSitePlayer) "open the host's player" else "ask"}" to {
                CloudflareSession.alwaysUseSitePlayer = !CloudflareSession.alwaysUseSitePlayer
                show(activity, site)
            },
            "Byse manual verification: ${if (CloudflareSession.manualBysePlayer) "use Byse's web player" else "automatic extractor"}" to {
                CloudflareSession.manualBysePlayer = !CloudflareSession.manualBysePlayer
                show(activity, site)
            },
            "Delete saved pages (fetch everything again)" to { clearPages(activity) },
            "Clear Cloudflare cookies" to { clearCookies(activity, site) },
            "Recent activity (what failed and why)" to { showActivity(activity) },
            deviceInfo(activity) to { show(activity, site) },
        )
        AlertDialog.Builder(activity)
            .setTitle("DoraStream")
            .setItems(actions.map { it.first }.toTypedArray()) { _, index -> actions[index].second() }
            .setNegativeButton("Close", null)
            .show()
    }

    /** An old WebView is the usual reason for a slow check, so show it where it can be found. */
    private fun deviceInfo(activity: Activity): String {
        val agent = runCatching { WebSettings.getDefaultUserAgent(activity) }.getOrNull().orEmpty()
        val version = Regex("Chrome/(\\d+)").find(agent)?.groupValues?.get(1) ?: "unknown"
        val seconds = CloudflareSession.lastDurationMs / 1000
        return "WebView version: $version" + if (seconds > 0) ", last check took ${seconds}s" else ""
    }

    private fun chooseLanguage(activity: Activity) {
        val options = AudioLanguage.OPTIONS
        AlertDialog.Builder(activity)
            .setTitle("Preferred audio language (all extensions)")
            .setSingleChoiceItems(
                options.map { it.second }.toTypedArray(),
                options.indexOfFirst { it.first == AudioLanguage.current },
            ) { dialog, index ->
                val applied = AudioLanguage.select(options[index].first)
                toast(activity, if (applied) "Audio language saved" else "This app version doesn't support that")
                dialog.dismiss()
            }
            .show()
    }

    private fun runCheck(activity: Activity, site: DoraStream) {
        toast(activity, "Checking…")
        scope.launch {
            val result = runCatching {
                CloudflareSolver.discard()
                CloudflareSolver.ensureReady(site.checkUrl, startedByUser = true)
            }
            toast(activity, result.exceptionOrNull()?.message ?: "Cloudflare check passed")
        }
    }

    private fun showActivity(activity: Activity) {
        val entries = ActivityLog.read()
        val content = entries.joinToString("\n").ifEmpty { "Nothing yet." }
        AlertDialog.Builder(activity)
            .setTitle("Recent activity, newest first")
            .setMessage(content)
            .setPositiveButton("Copy all") { _, _ -> copyActivity(activity, content, entries.size) }
            .setNeutralButton("Save to device") { _, _ -> saveActivity(activity, content) }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun copyActivity(activity: Activity, content: String, lineCount: Int) {
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("DoraStream activity log", content))
        toast(activity, "Copied $lineCount activity lines")
    }

    private fun saveActivity(activity: Activity, content: String) {
        toast(activity, "Saving activity log…")
        val appContext = activity.applicationContext
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { ActivityLog.saveToDevice(appContext, content) }
            }
            toast(
                activity,
                result.fold(
                    onSuccess = { "Activity log saved to $it" },
                    onFailure = { "Could not save activity log: ${it.message ?: "unknown error"}" },
                ),
            )
        }
    }

    private fun clearPages(activity: Activity) {
        scope.launch {
            SavedPages.clear()
            toast(activity, "Saved pages deleted")
        }
    }

    private fun clearCookies(activity: Activity, site: DoraStream) {
        scope.launch {
            CloudflareSolver.discard()
            CloudflareSession.clear(site.mainUrl)
            CloudflareSession.directRefused = false
            toast(activity, "Cloudflare cookies cleared")
        }
    }

    private fun toast(activity: Activity, message: String) =
        Toast.makeText(activity.applicationContext, message, Toast.LENGTH_LONG).show()

    /** The app may hand us a themed wrapper instead of the Activity itself. */
    private fun findActivity(context: Context): Activity? =
        generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>()
            .firstOrNull() ?: CommonActivity.activity
}
