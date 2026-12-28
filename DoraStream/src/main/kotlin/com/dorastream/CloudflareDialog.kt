package com.dorastream

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/** Shows Cloudflare's check, for when it needs the person or is taking long. */
class CloudflareDialog(activity: Activity, private val page: CloudflareWebPage) : PointerDialog(activity) {
    var cancelled = false
        private set

    /** Whether the person tapped the page, i.e. the check may not have passed by itself. */
    var touched = false
        private set

    private lateinit var status: TextView
    private lateinit var autoTick: CloudflareAutoTick

    @Suppress("DEPRECATION")
    override fun buildContent() {
        setOnCancelListener {
            cancelled = true
            autoTick.stop()
        }
        setOnDismissListener { autoTick.stop() }
        val pad = dp(if (isTv) 24 else 12)
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        root.setOnApplyWindowInsetsListener { _, insets ->
            column.setPadding(
                pad + insets.systemWindowInsetLeft,
                pad + insets.systemWindowInsetTop,
                pad + insets.systemWindowInsetRight,
                pad + insets.systemWindowInsetBottom,
            )
            insets
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titles = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(label("Cloudflare check", 16f, Color.WHITE))
        status = label("Loading the check…", 13f, Color.LTGRAY)
        titles.addView(status)
        header.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(button("Reload") { page.webView.reload() })
        header.addView(button("Cancel") { cancel() })
        column.addView(header)

        val pageHolder = object : FrameLayout(activity) {
            override fun onInterceptTouchEvent(ev: MotionEvent?): Boolean {
                touched = true
                autoTick.markUser()
                return false
            }
        }
        page.moveTo(pageHolder)
        autoTick = CloudflareAutoTick(page.webView) { !cancelled && page.alive }
        // On a TV a smaller page is less to draw, and less distance for the pointer to cover.
        val pageWidth = if (isTv) dp(TV_PAGE_WIDTH_DP) else ViewGroup.LayoutParams.MATCH_PARENT
        val holderParams = LinearLayout.LayoutParams(pageWidth, 0, 1f)
        holderParams.gravity = Gravity.CENTER_HORIZONTAL
        holderParams.topMargin = dp(8)
        column.addView(pageHolder, holderParams)

        val match = ViewGroup.LayoutParams.MATCH_PARENT
        root.addView(column, FrameLayout.LayoutParams(match, match))
        autoTick.start()
    }

    override fun scrollPage(pixels: Int) = page.webView.scrollBy(0, pixels)

    @SuppressLint("SetTextI18n")
    fun update(state: PageState, elapsedMs: Long) {
        val seconds = elapsedMs / 1000
        val version = page.engineVersion
        status.text = when {
            state == PageState.BLOCKED ->
                "Cloudflare is refusing this connection. Try another network, or turn off any VPN."
            state == PageState.NEEDS_USER && isTv ->
                "Move the pointer onto the box with the arrows, then press OK."
            state == PageState.NEEDS_USER -> "Tap the box. This closes by itself."
            elapsedMs > STUCK_MS && version != null && version < OLD_ENGINE ->
                "Still waiting (${seconds}s). This device's WebView is version $version, which may be too old " +
                    "for this check. Updating \"Android System WebView\" may help."
            elapsedMs > STUCK_MS -> "Still waiting (${seconds}s). If nothing is moving, try Reload."
            isTv ->
                "Cloudflare is checking this TV (${seconds}s). It can take a few minutes, and Reload starts it " +
                    "over. If a box appears, move the pointer onto it and press OK."
            else -> "If a box appears, tap it. This closes by itself."
        }
    }

    private companion object {
        const val TV_PAGE_WIDTH_DP = 480
        const val STUCK_MS = 5 * 60_000L

        /** Below this, a stalled check is worth blaming on the WebView itself. */
        const val OLD_ENGINE = 100
    }
}
