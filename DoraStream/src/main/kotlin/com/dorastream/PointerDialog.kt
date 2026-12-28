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
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView

/**
 * A full-screen window around a web page. A TV remote has no touch, so the arrows move a pointer
 * and OK taps where it points; the pointer covers the whole window, buttons included.
 *
 * A plain [Dialog] rather than a bottom sheet: there is no peek height, drag or outside tap that
 * can hide it by accident, and no fragment state for the app to close behind our back.
 */
abstract class PointerDialog(protected val activity: Activity) :
    Dialog(activity, android.R.style.Theme_Black_NoTitleBar) {

    protected val isTv = isTelevision(activity)
    protected lateinit var root: FrameLayout
        private set
    private lateinit var pointer: View

    /** Adds the window's contents to [root]. */
    protected abstract fun buildContent()

    /** Called when pushing the pointer against the top (negative) or bottom (positive) edge. */
    protected abstract fun scrollPage(pixels: Int)

    /** Called on every use of the remote, before it takes effect. */
    protected open fun onRemoteUsed() = Unit

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setCanceledOnTouchOutside(false)
        val match = WindowManager.LayoutParams.MATCH_PARENT
        window?.setLayout(match, match)
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Solid, so the app's screen behind isn't redrawn while the page needs the processor.
        root = FrameLayout(activity).apply { setBackgroundColor(Color.BLACK) }
        buildContent()
        pointer = PointerView(activity).apply { visibility = if (isTv) View.VISIBLE else View.GONE }
        root.addView(pointer, FrameLayout.LayoutParams(dp(POINTER_DP), dp(POINTER_DP)))
        setContentView(root, ViewGroup.LayoutParams(match, match))
        root.post { movePointer(root.width / 2f, root.height / 2f) }
    }

    protected fun showPointer(visible: Boolean) {
        pointer.visibility = if (visible) View.VISIBLE else View.GONE
    }

    fun close() {
        // The Activity may already be gone, taking the window with it.
        runCatching { if (isShowing) dismiss() }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode !in POINTER_KEYS) return super.dispatchKeyEvent(event)
        if (event.action != KeyEvent.ACTION_DOWN) return true
        val wasVisible = pointer.visibility == View.VISIBLE
        onRemoteUsed()
        if (!wasVisible) {
            showPointer(true)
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
        if (y < 0f || y > maxY) scrollPage(dp(if (y < 0f) -40 else 40))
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

    protected fun label(value: String, size: Float, color: Int) = TextView(activity).apply {
        text = value
        textSize = size
        setTextColor(color)
    }

    protected fun button(value: String, onClick: () -> Unit) = Button(activity).apply {
        text = value
        setOnClickListener { onClick() }
    }

    protected fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()

    /** An arrow whose tip is the view's top-left corner, so its translation is where it points. */
    @SuppressLint("ViewConstructor")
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
        const val TAP_MS = 80L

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
