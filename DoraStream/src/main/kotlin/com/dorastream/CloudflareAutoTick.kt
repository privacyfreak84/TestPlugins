package com.dorastream

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.webkit.WebView

/**
 * Reuses the in-progress Cloudflare page and gently presses its visible verification checkbox.
 * It stops as soon as the user interacts with the page or the check window closes.
 */
class CloudflareAutoTick(
    private val webView: WebView,
    private val isActive: () -> Boolean,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var started = false
    private var running = false
    private var userTookOver = false
    private var tries = 0

    private val tick = object : Runnable {
        override fun run() {
            if (!canAct() || tries >= MAX_TRIES) {
                running = false
                return
            }
            tries++
            tap { pressed ->
                if (pressed) {
                    running = false
                    ActivityLog.add("Cloudflare verification checkbox tapped automatically")
                } else if (canAct()) {
                    handler.postDelayed(this, RETRY_MS)
                }
            }
        }
    }

    fun start() {
        if (started || userTookOver || !CloudflareSession.autoTick || !isActive()) return
        started = true
        running = true
        tries = 0
        handler.postDelayed(tick, FIRST_TAP_MS)
    }

    fun markUser() {
        userTookOver = true
        running = false
        handler.removeCallbacks(tick)
    }

    fun stop() {
        running = false
        handler.removeCallbacks(tick)
    }

    private fun canAct(): Boolean =
        running && !userTookOver && CloudflareSession.autoTick &&
            webView.isAttachedToWindow && isActive()

    private fun tap(done: (Boolean) -> Unit) {
        webView.evaluateJavascript(FIND_CHECKBOX) { raw ->
            if (!canAct()) {
                done(false)
                return@evaluateJavascript
            }
            val parts = raw?.trim()?.trim('"')?.split(',').orEmpty()
            val x = parts.getOrNull(0)?.toFloatOrNull()
            val y = parts.getOrNull(1)?.toFloatOrNull()
            val dpr = parts.getOrNull(2)?.toFloatOrNull() ?: 1f
            if (x == null || y == null) {
                done(false)
                return@evaluateJavascript
            }

            // JavaScript coordinates are CSS pixels; MotionEvent coordinates are Android view pixels.
            val px = x * dpr
            val py = y * dpr
            if (px < 0f || py < 0f || px > webView.width || py > webView.height) {
                done(false)
                return@evaluateJavascript
            }

            val downTime = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, px, py, 0)
            webView.dispatchTouchEvent(down)
            down.recycle()

            // Always complete a sent touch, even if the dialog is dismissed during this short delay.
            handler.postDelayed({
                val up = MotionEvent.obtain(
                    downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, px, py, 0
                )
                webView.dispatchTouchEvent(up)
                up.recycle()
                done(true)
            }, RELEASE_MS)
        }
    }

    private companion object {
        const val FIRST_TAP_MS = 1_200L
        const val RETRY_MS = 1_500L
        const val RELEASE_MS = 70L
        const val MAX_TRIES = 8

        val FIND_CHECKBOX = """
            (function () {
              var frames = document.querySelectorAll('iframe[src*="challenges.cloudflare.com"]');
              for (var i = 0; i < frames.length; i++) {
                var rect = frames[i].getBoundingClientRect();
                if (rect.width > 0 && rect.height > 0) {
                  return [rect.left + 30, rect.top + rect.height / 2, window.devicePixelRatio || 1].join(',');
                }
              }
              return '';
            })()
        """.trimIndent()
    }
}
