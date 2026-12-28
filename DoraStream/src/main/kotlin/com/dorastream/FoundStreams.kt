package com.dorastream

import android.os.SystemClock

/** A stream the host's own player asked for, with what it sent along. */
class FoundStream(val label: String, val url: String, val headers: Map<String, String>)

/**
 * Streams seen in [SitePlayer], kept so the app's normal player can take over. The person has
 * started the video in the host's player by then, including any check the host has.
 */
object FoundStreams {
    /** Hosts sign these addresses for a limited time. */
    private const val KEEP_MS = 90 * 60_000L

    /** Asked for again this soon after being handed out, it evidently didn't play. */
    private const val FAILED_MS = 45_000L

    private class Entry(val stream: FoundStream, val foundAt: Long, var givenAt: Long = 0L)

    private val entries = HashMap<String, Entry>()

    @Synchronized
    fun put(episodeUrl: String, stream: FoundStream) {
        entries[episodeUrl] = Entry(stream, SystemClock.elapsedRealtime())
    }

    @Synchronized
    fun take(episodeUrl: String): FoundStream? {
        val entry = entries[episodeUrl] ?: return null
        val now = SystemClock.elapsedRealtime()
        val failed = entry.givenAt > 0 && now - entry.givenAt < FAILED_MS
        if (failed || now - entry.foundAt > KEEP_MS) {
            entries.remove(episodeUrl)
            if (failed) ActivityLog.add("The normal player couldn't play the stream from ${entry.stream.label}")
            return null
        }
        entry.givenAt = now
        return entry.stream
    }

    /** True for a playlist, which is what the normal player needs; single pieces of video are not. */
    fun isPlaylist(path: String?): Boolean = path.orEmpty().lowercase().endsWith(".m3u8")
}
