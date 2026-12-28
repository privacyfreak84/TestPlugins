package com.dorastream

import android.content.Context
import com.lagradost.cloudstream3.ErrorLoadingException
import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Keeps pages on the device so that browsing rarely needs Cloudflare at all. On an old TV one
 * check can take minutes, which costs far more than showing a list that is a few hours old.
 *
 * - Younger than the caller's `freshMs`: used as is, no network.
 * - Up to [KEEP_MS]: refreshed if that works without a check, otherwise used as is.
 * - Older: refreshed even if that takes a check, and still used if the check isn't passed.
 */
object SavedPages {
    const val HOUR_MS = 3_600_000L
    private const val KEEP_MS = 48 * HOUR_MS
    private const val MAX_FILES = 300
    private const val PREFETCH_START_MS = 5_000L
    private const val PREFETCH_GAP_MS = 2_000L

    private class Saved(val body: String, val ageMs: Long)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var folder: File? = null

    @Volatile
    private var prefetching: Job? = null

    fun init(context: Context) {
        folder = File(context.applicationContext.cacheDir, "dorastream_pages")
    }

    suspend fun load(url: String, checkUrl: String, freshMs: Long): String {
        val saved = read(url)
        if (saved != null && saved.ageMs < freshMs) return saved.body
        if (saved != null && saved.ageMs < KEEP_MS) return refresh(url) ?: saved.body

        val body = try {
            CloudflareHttp.load(url, checkUrl = checkUrl)
        } catch (e: ErrorLoadingException) {
            return saved?.body ?: throw e
        }
        if (isWorthSaving(body)) write(url, body)
        return body
    }

    /** A newer copy of [url] if one can be had without a check, or null. */
    suspend fun reload(url: String): String? = refresh(url)

    /** Makes the next [load] try for a newer copy, for when a saved page led nowhere. */
    suspend fun expire(url: String, freshMs: Long) = withContext(Dispatchers.IO) {
        fileFor(url)?.takeIf { it.exists() }?.setLastModified(System.currentTimeMillis() - freshMs)
        Unit
    }

    /** Quietly saves [urls] for later. Stops at the first one that would need a check. */
    fun prefetch(urls: List<String>, freshMs: Long) {
        prefetching?.cancel()
        prefetching = scope.launch {
            delay(PREFETCH_START_MS)
            for (url in urls) {
                val saved = read(url)
                if (saved != null && saved.ageMs < freshMs) continue
                refresh(url) ?: return@launch
                delay(PREFETCH_GAP_MS)
            }
        }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        prefetching?.cancel()
        folder?.deleteRecursively()
        Unit
    }

    private suspend fun refresh(url: String): String? {
        val body = CloudflareHttp.loadWithoutCheck(url)?.takeIf(::isWorthSaving) ?: return null
        write(url, body)
        return body
    }

    /** Error pages and empty lists must not stick around. */
    private fun isWorthSaving(body: String) =
        "anime-card" in body || "data-embed-id" in body || "id=\"seasonContent\"" in body

    private suspend fun read(url: String): Saved? = withContext(Dispatchers.IO) {
        val file = fileFor(url)?.takeIf { it.exists() } ?: return@withContext null
        runCatching {
            val body = GZIPInputStream(file.inputStream()).use { it.readBytes().toString(Charsets.UTF_8) }
            // A TV that lost its clock can put the file in the future; treat that as old.
            val age = System.currentTimeMillis() - file.lastModified()
            Saved(body, if (age < 0) KEEP_MS else age)
        }.getOrNull()
    }

    private suspend fun write(url: String, body: String) = withContext(Dispatchers.IO) {
        runCatching {
            val file = fileFor(url) ?: return@runCatching
            val dir = file.parentFile ?: return@runCatching
            dir.mkdirs()
            // Written aside and renamed, so a TV switched off halfway never leaves a broken page.
            val partial = File.createTempFile("page", ".tmp", dir)
            GZIPOutputStream(partial.outputStream()).use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (!partial.renameTo(file)) partial.delete()
            val files = dir.listFiles().orEmpty()
            if (files.size > MAX_FILES) {
                files.sortedBy { it.lastModified() }.take(files.size - MAX_FILES).forEach { it.delete() }
            }
        }
        Unit
    }

    private fun fileFor(url: String): File? = folder?.let { dir ->
        val hash = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
        File(dir, hash.joinToString("") { "%02x".format(it) } + ".gz")
    }
}
