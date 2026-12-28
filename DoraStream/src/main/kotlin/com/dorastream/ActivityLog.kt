package com.dorastream

import android.content.Context
import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The last few things that happened, readable from settings, since a TV has no easy logcat. */
object ActivityLog {
    private const val PREFS = "dorastream_log"
    private const val KEY = "lines"
    private const val MAX_LINES = 40

    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    @Synchronized
    fun add(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val lines = (listOf("$time  $message") + read()).take(MAX_LINES)
        prefs?.edit()?.putString(KEY, lines.joinToString("\n"))?.apply()
    }

    /** Newest first. */
    fun read(): List<String> = prefs?.getString(KEY, null)?.split("\n").orEmpty()
}
