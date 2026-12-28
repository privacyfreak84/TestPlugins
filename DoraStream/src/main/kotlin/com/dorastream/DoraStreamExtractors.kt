package com.dorastream

import com.fasterxml.jackson.databind.JsonNode
import android.util.Base64
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.Filesim
import com.lagradost.cloudstream3.extractors.StreamSB
import com.lagradost.cloudstream3.extractors.StreamWishExtractor
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.JsUnpacker
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody

private const val BYSE_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

private const val ABYSS_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

private val byseJson by lazy { jacksonObjectMapper() }

/**
 * Byse's current embed flow. The embed domain is assigned by Byse to the video owner,
 * so preserve the exact incoming host rather than rewriting it to a shared player domain.
 */
open class ByseSX : ExtractorApi() {
    override var name = "Byse"
    override var mainUrl = "https://byse.sx"
    override val requiresReferer = true

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink>? = runCatching {
        val uri = URI(url)
        val embedCode = uri.path.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Byse embed URL had no video code")
        val origin = uri.scheme + "://" + uri.authority
        val headers = mutableMapOf(
            "User-Agent" to BYSE_USER_AGENT,
            "Accept" to "application/json, text/plain, */*",
            "Referer" to url,
            "Origin" to origin,
        )

        // The code belongs to the original assigned embed URL. The frame may live on another host,
        // but its API routes continue to use this same code.
        val details = getJson("details", origin + "/api/videos/" + embedCode + "/details", headers)
        val frameUrl = details.path("embed_frame_url").asText()
            .takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Byse details did not include an embed frame URL")
        val frameUri = URI(frameUrl)
        val frameBase = frameUri.scheme + "://" + frameUri.authority

        headers["Referer"] = frameUrl
        headers["Origin"] = frameBase

        // Current Byse challenge protocol: its enc-byse service creates the attestation payload.
        val challenge = postJson(
            "access challenge",
            frameBase + "/api/videos/access/challenge",
            null,
            headers,
        )
        val signedChallengeResponse = postJson(
            "challenge signing",
            "https://enc-dec.app/api/enc-byse",
            byseJson.writeValueAsString(mapOf("data" to challenge)),
            mapOf("User-Agent" to BYSE_USER_AGENT, "Accept" to "application/json"),
        )
        val signedChallenge = apiResult("challenge signing", signedChallengeResponse)

        val attestation = postJson(
            "attestation",
            frameBase + "/api/videos/access/attest",
            byseJson.writeValueAsString(signedChallenge),
            headers,
        )
        val token = attestation.path("token").asText()
        val viewerId = attestation.path("viewer_id").asText()
        val deviceId = attestation.path("device_id").asText()
        if (token.isBlank() || viewerId.isBlank() || deviceId.isBlank()) {
            throw IllegalStateException("Byse attestation omitted its token or device identifiers")
        }

        val fingerprint = mapOf(
            "fingerprint" to mapOf(
                "token" to token,
                "viewer_id" to viewerId,
                "device_id" to deviceId,
                "confidence" to attestation.path("confidence").asDouble(1.0),
            )
        )
        // The player expects the parent-page context only after access attestation succeeds.
        headers["X-Embed-Parent"] = url
        headers["Cookie"] = "byse_viewer_id=" + viewerId + "; byse_device_id=" + deviceId

        // The current platform routes captcha and playback through the /embed/ API namespace.
        val captcha = postJson(
            "captcha",
            frameBase + "/api/videos/" + embedCode + "/embed/captcha",
            byseJson.writeValueAsString(fingerprint),
            headers,
        )
        val powNonce = captcha.path("pow_nonce").asText()
        val powToken = captcha.path("pow_token").asText()
        if (powNonce.isBlank() || powToken.isBlank()) {
            throw IllegalStateException("Byse captcha response omitted its proof-of-work challenge")
        }

        val solution = solveByseProof(powNonce, captcha.path("pow_difficulty").asInt())
            ?: throw IllegalStateException("Byse proof-of-work did not complete within 20 seconds")
        val verification = postJson(
            "captcha verification",
            frameBase + "/api/videos/" + embedCode + "/embed/captcha/verify",
            byseJson.writeValueAsString(
                mapOf(
                    "pow_token" to powToken,
                    "solution" to solution,
                    "fingerprint" to fingerprint["fingerprint"],
                )
            ),
            headers,
        )
        val captchaToken = verification.path("token").asText()
        if (captchaToken.isBlank()) {
            throw IllegalStateException("Byse captcha verification did not return a token")
        }
        headers["X-Captcha-Token"] = captchaToken

        val playback = postJson(
            "playback",
            frameBase + "/api/videos/" + embedCode + "/embed/playback",
            byseJson.writeValueAsString(fingerprint),
            headers,
        )

        val directSources = playback.path("sources")
        val sourceNodes = if (directSources.isArray && !directSources.isEmpty) {
            directSources
        } else {
            val decryptedResponse = postJson(
                "playback decryption",
                "https://enc-dec.app/api/dec-byse",
                byseJson.writeValueAsString(mapOf("data" to playback)),
                mapOf("User-Agent" to BYSE_USER_AGENT, "Accept" to "application/json"),
            )
            apiResult("playback decryption", decryptedResponse).path("sources")
        }
        if (!sourceNodes.isArray) {
            throw IllegalStateException("Byse decrypted playback contained no sources")
        }

        val streamHeaders = mapOf(
            "User-Agent" to BYSE_USER_AGENT,
            "Referer" to frameBase,
            "Origin" to frameBase,
        )
        sourceNodes.mapNotNull { source ->
            val streamUrl = source.path("url").asText().takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val sourceQuality = source.path("quality").asText()
            val sourceLabel = source.path("label").asText().ifBlank {
                sourceQuality.ifBlank { name }
            }
            val mimeType = source.path("mime_type").asText()
            val linkType = if (
                mimeType.contains("mpegurl", ignoreCase = true) ||
                streamUrl.contains(".m3u8", ignoreCase = true)
            ) ExtractorLinkType.M3U8 else INFER_TYPE
            newExtractorLink(name, sourceLabel, streamUrl, linkType) {
                this.referer = frameBase
                this.headers = streamHeaders
                quality = Regex("""\d{3,4}""")
                    .find(sourceQuality + " " + sourceLabel)?.value?.toIntOrNull()
                    ?: source.path("height").asInt(Qualities.Unknown.value)
            }
        }.takeIf { it.isNotEmpty() }
    }.onFailure {
        val host = runCatching { URI(url).host }.getOrNull().orEmpty()
        ActivityLog.add("Byse host=" + host + " failed: " + it.javaClass.simpleName + " " + it.message.orEmpty())
    }.getOrNull()

    private suspend fun getJson(
        stage: String,
        url: String,
        headers: Map<String, String>,
    ): JsonNode {
        val response = app.get(url, headers = headers)
        return parseJsonResponse(stage, url, response.code, response.text)
    }

    private suspend fun postJson(
        stage: String,
        url: String,
        body: String?,
        headers: Map<String, String>,
    ): JsonNode {
        val response = if (body == null) {
            app.post(url, headers = headers)
        } else {
            app.post(
                url,
                headers = headers,
                requestBody = body.toRequestBody("application/json".toMediaTypeOrNull()),
            )
        }
        return parseJsonResponse(stage, url, response.code, response.text)
    }

    private fun parseJsonResponse(stage: String, url: String, code: Int, body: String): JsonNode {
        val host = runCatching { URI(url).host }.getOrNull().orEmpty()
        if (code !in 200..299) {
            val excerpt = body.replace(Regex("""\s+"""), " ").take(140)
            throw IllegalStateException(stage + " HTTP " + code + " from " + host + ": " + excerpt)
        }
        return runCatching { byseJson.readTree(body) }.getOrElse {
            val excerpt = body.replace(Regex("""\s+"""), " ").take(140)
            throw IllegalStateException(stage + " returned non-JSON from " + host + ": " + excerpt, it)
        }
    }

    private fun apiResult(stage: String, response: JsonNode): JsonNode {
        val status = response.path("status").asInt(-1)
        if (status != 200) {
            val detail = response.path("error").asText().ifBlank {
                response.path("message").asText()
            }
            throw IllegalStateException(stage + " API status=" + status + " " + detail.take(120))
        }
        val result = response.path("result")
        if (result.isMissingNode || result.isNull) {
            throw IllegalStateException(stage + " API response omitted its result")
        }
        return result
    }

    /** Bounded port of Byse's current proof-of-work challenge. */
    private suspend fun solveByseProof(nonce: String, difficulty: Int): String? =
        withContext(Dispatchers.Default) {
            if (difficulty <= 0) return@withContext "0"
            val prefix = (nonce + ":").toByteArray(Charsets.US_ASCII)
            val startedAt = System.currentTimeMillis()
            var counter = 0L
            while (System.currentTimeMillis() - startedAt <= 20_000L) {
                repeat(1024) {
                    if (counter % 128L == 0L) kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val bytes = prefix + counter.toString().toByteArray(Charsets.US_ASCII)
                    if (leadingZeroBits(powHash(bytes)) >= difficulty) {
                        return@withContext counter.toString()
                    }
                    counter++
                }
            }
            null
        }

    private fun powHash(data: ByteArray): IntArray {
        val state = intArrayOf(1779033703, 3144134277.toInt(), 1013904242, 2773480762.toInt())
        for (byte in data) {
            state[0] = Integer.rotateLeft(state[0] + (byte.toInt() and 0xff), 7)
            mix(state)
        }
        repeat(8) { mix(state) }
        val table = IntArray(512)
        for (index in table.indices) {
            mix(state)
            table[index] = state[0] xor state[2]
        }
        repeat(2) {
            for (index in table.indices) {
                val lookup = table[index] and 511
                var value = Integer.rotateLeft(table[index] + table[lookup], 13)
                value = value xor (table[(index + 1) and 511] * -1640531535)
                table[index] = value
                state[0] = state[0] xor value
                mix(state)
            }
        }
        return IntArray(8) { block ->
            mix(state)
            var value = state[0]
            for (index in block * 64 until block * 64 + 64) {
                value = Integer.rotateLeft(value + table[index], 5)
                value = value xor (table[index] * -2048144777)
            }
            state[2] xor value
        }
    }

    private fun mix(state: IntArray) {
        state[0] += state[1]
        state[3] = Integer.rotateLeft(state[3] xor state[0], 16)
        state[2] += state[3]
        state[1] = Integer.rotateLeft(state[1] xor state[2], 12)
        state[0] += state[1]
        state[3] = Integer.rotateLeft(state[3] xor state[0], 8)
        state[2] += state[3]
        state[1] = Integer.rotateLeft(state[1] xor state[2], 7)
    }

    private fun leadingZeroBits(words: IntArray): Int {
        var total = 0
        for (word in words) {
            if (word == 0) total += 32 else return total + Integer.numberOfLeadingZeros(word)
        }
        return total
    }
}

/** Keep compatibility with the older Byse alias used by existing episode pages. */
class ByseVepoin : ByseSX() {
    override var mainUrl = "https://bysevepoin.com"
}

/** Byse's currently documented assigned embed domains. */
class ByseSayeveum : ByseSX() {
    override var mainUrl = "https://bysesayeveum.com"
}

class ByseRaguci : ByseSX() {
    override var mainUrl = "https://byseraguci.com"
}

class ByseMfw09 : ByseSX() {
    override var mainUrl = "https://mfw09.org"
}

/**
 * Abyss player (formerly Hydrax). Its datas payload is decoded locally so playback
 * does not depend on the external enc-dec.app decryption service.
 */
open class Abyass : ExtractorApi() {
    override val name = "Abyass"
    override var mainUrl = "https://abyssplayer.com"
    override val requiresReferer = true

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink>? = runCatching {
        val uri = URI(url)
        val queryId = uri.rawQuery.orEmpty()
            .split("&")
            .firstOrNull { it.substringBefore("=") == "v" }
            ?.substringAfter("=")
            ?.takeIf { it.isNotBlank() }
        val pathId = uri.path.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
        val contentId = queryId ?: pathId
            ?: throw IllegalArgumentException("Abyss URL had no video id")

        val inputHost = uri.host.orEmpty()
        val playerHost = if (
            inputHost == "player.abyssplayer.com" || inputHost.endsWith(".abyssplayer.com")
        ) inputHost else "player.abyssplayer.com"
        val pageUrl = "https://" + playerHost + "/?v=" + contentId
        val pageHeaders = mapOf(
            "User-Agent" to ABYSS_USER_AGENT,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            // Match the player embed request: the embed URL itself is the page referer.
            "Referer" to url,
        )

        val pageResponse = app.get(pageUrl, headers = pageHeaders)
        if (pageResponse.code !in 200..299) {
            throw IllegalStateException("Abyss player page HTTP " + pageResponse.code + " on " + playerHost)
        }
        val html = pageResponse.text
        val encoded = Regex("""(?:const|var)\\s+datas\\s*=\\s*"([^"]+)"""")
            .find(html)?.groupValues?.get(1)

        val streamHeaders = mapOf(
            "User-Agent" to ABYSS_USER_AGENT,
            "Referer" to pageUrl,
        )

        if (encoded.isNullOrBlank()) {
            val legacyUrl = legacyAbyssUrl(html)
            if (legacyUrl != null) {
                return@runCatching listOf(newExtractorLink(name, name + " - Video", legacyUrl, INFER_TYPE) {
                    this.referer = pageUrl
                    this.headers = streamHeaders
                    quality = Qualities.Unknown.value
                })
            }
            throw IllegalStateException("Abyss player page did not contain a datas or legacy source payload")
        }

        val datas = decodeAbyssDatas(encoded)
            ?: throw IllegalStateException("Abyss datas payload was not valid base64 JSON")
        val mediaNode = datas.path("media")
        val media = when {
            mediaNode.isObject -> mediaNode
            mediaNode.isTextual -> decryptAbyssMedia(mediaNode.asText(), datas)
            else -> null
        } ?: throw IllegalStateException("Abyss datas payload did not contain readable media")

        val links = mutableListOf<ExtractorLink>()
        val hls = media.path("hls")
        val mainPlaylist = hls.path("file").asText().ifBlank { hls.path("url").asText() }
        if (mainPlaylist.isNotBlank()) {
            addAbyssLink(
                links = links,
                pageUrl = pageUrl,
                streamHeaders = streamHeaders,
                rawUrl = mainPlaylist,
                label = hls.path("label").asText().ifBlank { "HLS" },
                isHls = true,
            )
        }

        val hlsSources = hls.path("sources")
        if (hlsSources.isArray) {
            hlsSources.forEach { source ->
                // The host exposes separate audio-only entries in this array.
                if (source.path("language").asText().isNotBlank()) return@forEach
                val raw = source.path("file").asText().ifBlank { source.path("url").asText() }
                if (raw.isBlank() || !raw.contains(".m3u8", ignoreCase = true)) return@forEach
                addAbyssLink(
                    links = links,
                    pageUrl = pageUrl,
                    streamHeaders = streamHeaders,
                    rawUrl = raw,
                    label = source.path("label").asText().ifBlank { "HLS" },
                    isHls = true,
                )
            }
        }

        val mp4 = media.path("mp4")
        val mp4Sources = mp4.path("sources")
        if (mp4Sources.isArray) {
            mp4Sources.forEach { source ->
                if (!source.path("status").asBoolean(true)) return@forEach
                val label = source.path("label").asText().ifBlank { "Video" }
                val codec = source.path("codec").asText()
                val displayLabel = if (codec.isBlank()) label else label + " " + codec

                val file = source.path("file").asText()
                val resolvedFile = if (file.isNotBlank()) {
                    resolveAbyssUrl(pageUrl, file)?.let { appendMp4Extension(it) }
                } else null

                val base = source.path("url").asText()
                val path = source.path("path").asText()
                val direct = if (base.isNotBlank() && path.isNotBlank()) {
                    base.trimEnd('/') + "/" + path.trimStart('/')
                } else null

                val streamUrl = resolvedFile
                    ?: direct
                    ?: soraAbyssUrl(source, mp4, datas)
                    ?: return@forEach

                addAbyssLink(
                    links = links,
                    pageUrl = pageUrl,
                    streamHeaders = streamHeaders,
                    rawUrl = streamUrl,
                    label = displayLabel,
                    isHls = false,
                )
            }
        }

        links.distinctBy { it.url }.takeIf { it.isNotEmpty() }
            ?: throw IllegalStateException("Abyss media payload contained no playable HLS or MP4 sources")
    }.onFailure {
        val host = runCatching { URI(url).host }.getOrNull().orEmpty()
        ActivityLog.add("Abyss input=" + host + " failed: " + it.javaClass.simpleName + " " + it.message.orEmpty())
    }.getOrNull()

    private fun addAbyssLink(
        links: MutableList<ExtractorLink>,
        pageUrl: String,
        streamHeaders: Map<String, String>,
        rawUrl: String,
        label: String,
        isHls: Boolean,
    ) {
        val streamUrl = resolveAbyssUrl(pageUrl, rawUrl) ?: return
        val linkType = if (isHls) ExtractorLinkType.M3U8 else INFER_TYPE
        links += newExtractorLink(name, name + " - " + label, streamUrl, linkType) {
            this.referer = pageUrl
            this.headers = streamHeaders
            quality = Regex("""(\\d{3,4})p?""")
                .find(label)?.groupValues?.get(1)?.toIntOrNull()
                ?: Qualities.Unknown.value
        }
    }

    private fun decodeAbyssDatas(encoded: String): JsonNode? {
        val bytes = runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull() ?: return null
        val decoded = bytes.toString(Charsets.ISO_8859_1)
        return runCatching { byseJson.readTree(decoded) }.getOrNull()
    }

    private fun decryptAbyssMedia(encrypted: String, datas: JsonNode): JsonNode? {
        val userId = datas.path("user_id").asText().takeIf { it.isNotBlank() } ?: return null
        val slug = datas.path("slug").asText().takeIf { it.isNotBlank() } ?: return null
        val md5Id = datas.path("md5_id").asText().takeIf { it.isNotBlank() } ?: return null
        val ciphertext = ByteArray(encrypted.length) { index -> encrypted[index].code.toByte() }
        val plaintext = abyssAesCtr(ciphertext, userId + ":" + slug + ":" + md5Id) ?: return null
        return runCatching { byseJson.readTree(plaintext.toString(Charsets.UTF_8)) }.getOrNull()
    }

    private fun abyssAesCtr(data: ByteArray, seed: String): ByteArray? = runCatching {
        val firstDot = seed.indexOf('.')
        val withoutDot = if (firstDot == -1) seed else seed.removeRange(firstDot, firstDot + 1)
        val cleaned = withoutDot.replace(":", "").replace("-", "")
        val source = if (cleaned.isNotEmpty() && cleaned.all { it.isDigit() }) {
            ByteArray(seed.length) { index ->
                val char = seed[index]
                if (char.isDigit()) char.digitToInt().toByte() else char.code.toByte()
            }
        } else {
            seed.toByteArray()
        }

        val digest = MessageDigest.getInstance("MD5").digest(source)
        val hexChars = "0123456789abcdef"
        val key = ByteArray(32) { index ->
            val value = digest[index / 2].toInt() and 0xff
            val hex = if (index % 2 == 0) value ushr 4 else value and 15
            hexChars[hex].code.toByte()
        }
        Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                IvParameterSpec(key.copyOfRange(0, 16)),
            )
        }.doFinal(data)
    }.getOrNull()

    private fun soraAbyssUrl(source: JsonNode, mp4: JsonNode, datas: JsonNode): String? {
        val size = source.path("size").asText().takeIf { it.isNotBlank() } ?: return null
        val resId = source.path("res_id").asText().takeIf { it.isNotBlank() } ?: return null
        val sub = source.path("sub").asText().takeIf { it.isNotBlank() } ?: return null
        val md5Id = datas.path("md5_id").asText().takeIf { it.isNotBlank() } ?: return null
        val slug = datas.path("slug").asText().takeIf { it.isNotBlank() } ?: return null
        val domains = mp4.path("domains")
        if (!domains.isArray) return null
        val domain = domains.firstOrNull { it.asText().contains(sub) }?.asText() ?: return null

        val encryptedPath = abyssAesCtr(
            ("/mp4/" + md5Id + "/" + resId + "/" + size + "?v=" + slug).toByteArray(Charsets.UTF_8),
            size,
        ) ?: return null
        val first = Base64.encodeToString(encryptedPath, Base64.NO_WRAP).replace("=", "")
        val token = Base64.encodeToString(first.toByteArray(Charsets.UTF_8), Base64.NO_WRAP).replace("=", "")
        val origin = if (domain.startsWith("http", ignoreCase = true)) {
            domain.trimEnd('/')
        } else {
            "https://" + domain
        }
        return origin + "/sora/" + size + "/" + token
    }

    private fun resolveAbyssUrl(base: String, raw: String): String? =
        runCatching { URI(base).resolve(raw).toString() }.getOrNull()

    private fun appendMp4Extension(url: String): String =
        if (url.contains("ext=")) url else url + if (url.contains("?")) "&ext=.mp4" else "?ext=.mp4"

    private fun legacyAbyssUrl(html: String): String? {
        val encoded = Regex("""(?<![\\w$])[\\w$]+='([A-Za-z0-9+/=]{30,})_'""")
            .find(html)?.groupValues?.get(1)
        if (!encoded.isNullOrBlank()) {
            val customAlphabet = "RB0fpH8ZEyVLkv7c2i6MAJ5u3IKFDxlS1NTsnGaqmXYdUrtzjwObCgQP94hoeW+/="
            val standardAlphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
            val standard = encoded.map { char ->
                val index = customAlphabet.indexOf(char)
                if (index in 0 until 64) standardAlphabet[index] else '='
            }.joinToString("")
            val bytes = runCatching { Base64.decode(standard, Base64.DEFAULT) }.getOrNull()
            val legacy = bytes?.toString(Charsets.UTF_8)?.let { runCatching { byseJson.readTree(it) }.getOrNull() }
            val domain = legacy?.path("domain")?.asText().orEmpty()
            val id = legacy?.path("id")?.asText().orEmpty()
            if (domain.isNotBlank() && id.isNotBlank()) return "https://" + domain.trim('/') + "/" + id
        }

        val domain = Regex("""['"]domain['"]\\s*:\\s*['"]([^'"]+)['"]""")
            .find(html)?.groupValues?.get(1) ?: return null
        val id = Regex("""['"]id['"]\\s*:\\s*['"]([^'"]+)['"]""")
            .find(html)?.groupValues?.get(1) ?: return null
        return "https://" + domain.trim('/') + "/" + id
    }
}

/** Direct player subdomain variant for pages that use player.abyssplayer.com. */
class AbyassPlayer : Abyass() {
    override var mainUrl = "https://player.abyssplayer.com"
}

/** Original Vtbe unpacker. */
class Vtbe : ExtractorApi() {
    override val name = "Vtbe"
    override val mainUrl = "https://vtbe.to"
    override val requiresReferer = true

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink>? {
        val packed = app.get(url, referer = mainUrl).document
            .selectFirst("script:containsData(function(p,a,c,k,e,d))")?.data()
            ?: return null
        val unpacked = JsUnpacker(packed).unpack() ?: return null
        val streamUrl = Regex("""sources:\[\{file:"(.*?)"""")
            .find(unpacked)?.groupValues?.get(1)
            ?: return null
        return listOf(newExtractorLink(name, name, streamUrl, INFER_TYPE) {
            this.referer = referer.orEmpty()
            quality = Qualities.Unknown.value
        })
    }
}

/** The original FileMoon-in alias used Filesim's extractor implementation. */
class FileMoonIN : Filesim() {
    override val mainUrl = "https://filemoon.in"
    override val name = "FileMoonSx"
}

/** The original waaw host is an additional StreamSB domain. */
class Waaw : StreamSB() {
    override var mainUrl = "https://waaw.to"
}

/** The original StreamWish handler used the wishfast.top host. */
class Wishfast : StreamWishExtractor() {
    override var name = "StreamWish"
    override var mainUrl = "https://wishfast.top"
}
