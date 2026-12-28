package com.dorastream

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The last few things that happened, readable from settings, since a TV has no easy logcat. */
object ActivityLog {
    private const val PREFS = "dorastream_log"
    private const val KEY = "lines"
    // Keep enough history to make a useful bug report, even when several hosts fail in succession.
    private const val MAX_LINES = 200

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

    /**
     * Exports the complete retained log. Android 10+ writes directly to Downloads/DoraStream
     * through MediaStore, without asking for broad storage permission. Older Android versions
     * use the app's Documents directory.
     *
     * @return A user-readable location for the saved file.
     */
    fun saveToDevice(context: Context, content: String): String {
        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val fileName = "DoraStream-activity-$timestamp.txt"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOWNLOADS}/DoraStream",
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Android could not create the log file")

            try {
                val output = context.contentResolver.openOutputStream(uri, "w")
                    ?: throw IllegalStateException("Android could not open the log file")
                output.bufferedWriter(Charsets.UTF_8).use { it.write(content) }
                val ready = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                context.contentResolver.update(uri, ready, null, null)
                return "Downloads/DoraStream/$fileName"
            } catch (error: Throwable) {
                runCatching { context.contentResolver.delete(uri, null, null) }
                throw error
            }
        }

        val directory = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
            ?.let { File(it, "DoraStream") }
            ?: File(context.filesDir, "DoraStream")
        if (!directory.exists() && !directory.mkdirs()) {
            throw IllegalStateException("Could not create the app's Documents folder")
        }
        val file = File(directory, fileName)
        file.writeText(content, Charsets.UTF_8)
        return file.absolutePath
    }
}
