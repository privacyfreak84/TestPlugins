package com.dorastream

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Full-screen window showing Cloudflare's check. A plain [Dialog] rather than a bottom sheet:
 * there is no peek height, drag or outside tap that can hide it by accident, and no fragment state
 * for the app to close behind our back.
 */
class CloudflareDialog(private val activity: Activity, private val page: CloudflareWebPage) :
    Dialog(activity, android.R.style.Theme_Black_NoTitleBar) {

    var cancelled = false
        private set

    private val density = activity.resources.displayMetrics.density
    private val isTv = isTelevision(activity)

    private lateinit var root: FrameLayout
    private lateinit var status: TextView
    private lateinit var pointer: PointerView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setCanceledOnTouchOutside(false)
        setOnCancelListener { cancelled = true }
        window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildLayout())
    }

    @Suppress("DEPRECATION")
    @SuppressLint("SetTextI18n")
    private fun buildLayout(): View {
        val pad = dp(if (isTv) 24 else 12)
        // Solid, so the app's screen behind isn't redrawn while the check needs the processor.
        root = FrameLayout(activity).apply { setBackgroundColor(Color.BLACK) }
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

        val pageHolder = FrameLayout(activity)
        page.moveTo(pageHolder)
        // On a TV a smaller page is less to draw, and less distance for the pointer to cover.
        val pageWidth = if (isTv) dp(TV_PAGE_WIDTH_DP) else ViewGroup.LayoutParams.MATCH_PARENT
        val holderParams = LinearLayout.LayoutParams(pageWidth, 0, 1f)
        holderParams.gravity = Gravity.CENTER_HORIZONTAL
        holderParams.topMargin = dp(8)
        column.addView(pageHolder, holderParams)

        val match = ViewGroup.LayoutParams.MATCH_PARENT
        root.addView(column, FrameLayout.LayoutParams(match, match))
        pointer = PointerView(activity).apply { visibility = if (isTv) View.VISIBLE else View.GONE }
        root.addView(pointer, FrameLayout.LayoutParams(dp(POINTER_DP), dp(POINTER_DP)))
        root.post { movePointer(root.width / 2f, root.height / 2f) }
        return root
    }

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
                "Cloudflare is preparing its check (${seconds}s). This can take a few minutes on a TV, and Reload " +
                    "starts it over. When a box appears, move the pointer onto it and press OK."
            else -> "If a box appears, tap it. This closes by itself."
        }
    }

    fun close() {
        // The Activity may already be gone, taking the window with it.
        runCatching { if (isShowing) dismiss() }
    }

    // A TV remote has no touch, so the arrows move a pointer and OK taps where it points. The
    // pointer covers the whole window, so it reaches Reload and Cancel as well as the page.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode !in POINTER_KEYS) return super.dispatchKeyEvent(event)
        if (event.action != KeyEvent.ACTION_DOWN) return true
        if (pointer.visibility != View.VISIBLE) {
            pointer.visibility = View.VISIBLE
            return true
        }
        val step = dp(12) + dp(4) * event.repeatCount.coerceAtMost(12).toFloat()
        val x = pointer.translationX
        val y = pointer.translationY
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> movePointer(x, y - step)
            KeyEvent.KEYCODE_DPAD_DOWN -> movePointer(x, y + step)
            KeyEvent.KEYCODE_DPAD_LEFT -> movePointer(x - step, y)
            KeyEvent.KEYCODE_DPAD_RIGHT -> movePointer(x + step, y)
            else -> if (event.repeatCount == 0) tap(x, y)
        }
        return true
    }

    private fun movePointer(x: Float, y: Float) {
        val edge = dp(4).toFloat()
        val maxX = (root.width - edge).coerceAtLeast(0f)
        val maxY = (root.height - edge).coerceAtLeast(0f)
        // Pushing against the top or bottom scrolls the page.
        if (y < 0f || y > maxY) page.webView.scrollBy(0, dp(if (y < 0f) -40 else 40))
        pointer.translationX = x.coerceIn(0f, maxX)
        pointer.translationY = y.coerceIn(0f, maxY)
    }

    private fun tap(x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        send(MotionEvent.ACTION_DOWN, down, x, y)
        root.postDelayed({ send(MotionEvent.ACTION_UP, down, x, y) }, TAP_MS)
    }

    private fun send(action: Int, downTime: Long, x: Float, y: Float) {
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        root.dispatchTouchEvent(event)
        event.recycle()
    }

    private fun label(value: String, size: Float, color: Int) = TextView(activity).apply {
        text = value
        textSize = size
        setTextColor(color)
    }

    private fun button(value: String, onClick: () -> Unit) = Button(activity).apply {
        text = value
        setOnClickListener { onClick() }
    }

    private fun dp(value: Int) = (value * density).toInt()

    /** An arrow whose tip is the view's top-left corner, so its translation is where it points. */
    private class PointerView(context: Context) : View(context) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
        }
        private val arrow = Path()

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            val u = w / 28f
            outline.strokeWidth = 2.5f * u
            arrow.reset()
            arrow.moveTo(0f, 0f)
            arrow.lineTo(0f, 22f * u)
            arrow.lineTo(5.5f * u, 16.5f * u)
            arrow.lineTo(10.5f * u, 27f * u)
            arrow.lineTo(14.5f * u, 25f * u)
            arrow.lineTo(9.5f * u, 14.5f * u)
            arrow.lineTo(16.5f * u, 14.5f * u)
            arrow.close()
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawPath(arrow, fill)
            canvas.drawPath(arrow, outline)
        }
    }

    private companion object {
        const val POINTER_DP = 26
        const val TV_PAGE_WIDTH_DP = 480
        const val TAP_MS = 80L
        const val STUCK_MS = 5 * 60_000L

        /** Below this, a stalled check is worth blaming on the WebView itself. */
        const val OLD_ENGINE = 100

        val POINTER_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
        )
    }
}
