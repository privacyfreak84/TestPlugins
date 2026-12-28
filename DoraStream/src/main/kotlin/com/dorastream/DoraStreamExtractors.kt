package com.dorastream

import android.util.Base64
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.SubtitleFile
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
import java.math.BigInteger
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody

private const val BYSE_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/156.0.0.0 Safari/537.36"

private val byseJson by lazy { jacksonObjectMapper() }

/** The original DoraBash Byse embed protocol, including its signed challenge and encrypted playback. */
open class ByseSX : ExtractorApi() {
    override var name = "Byse"
    override var mainUrl = "https://byse.sx"
    override val requiresReferer = true

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink>? = runCatching {
        val uri = URI(url)
        val embedCode = Regex("/e/([A-Za-z0-9]+)", RegexOption.IGNORE_CASE)
            .find(uri.path)?.groupValues?.get(1)
            ?: uri.path.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
            ?: return null

        val parentUrl = referer?.takeIf { it.isNotBlank() } ?: url
        val parentHost = runCatching { URI(parentUrl).host }.getOrNull().orEmpty()
        val embedHeaders = mapOf(
            "X-Embed-Origin" to parentHost,
            "X-Embed-Referer" to parentUrl,
            "X-Embed-Parent" to url,
        )
        val origin = uri.scheme + "://" + uri.authority
        val detailsHeaders = mapOf(
            "User-Agent" to BYSE_USER_AGENT,
            "Referer" to url,
        ) + embedHeaders
        val details = byseJson.readTree(
            app.get("$origin/api/videos/$embedCode/embed/details", headers = detailsHeaders).text
        )
        val frameUrl = details.path("embed_frame_url").asText(url)
        val frameUri = URI(frameUrl)
        val frameBase = frameUri.scheme + "://" + frameUri.authority
        val frameCode = embedCode
        val frameHeaders = mapOf(
            "Origin" to frameBase,
            "Referer" to frameUrl,
            "User-Agent" to BYSE_USER_AGENT,
        )

        val fingerprintInfo = getFingerprint(frameBase)
            ?: throw IllegalStateException("Byse could not attest this client")
        val fingerprint = mapOf(
            "token" to fingerprintInfo.token,
            "viewer_id" to fingerprintInfo.viewerId,
            "device_id" to fingerprintInfo.deviceId,
        )
        val cookie = "byse_viewer_id=${fingerprintInfo.viewerId}; byse_device_id=${fingerprintInfo.deviceId}"
        val sessionHeaders = frameHeaders + embedHeaders + ("Cookie" to cookie)

        val captcha = postJson(
            "$frameBase/api/videos/$frameCode/embed/captcha",
            byseJson.writeValueAsString(mapOf("fingerprint" to fingerprint)),
            sessionHeaders,
        )
        val powNonce = captcha.path("pow_nonce").asText()
        val powDifficulty = captcha.path("pow_difficulty").asInt()
        val powToken = captcha.path("pow_token").asText()
        if (powNonce.isBlank() || powToken.isBlank()) {
            throw IllegalStateException("Byse did not return a proof-of-work challenge")
        }
        val solution = solveByseProof(powNonce, powDifficulty)

        val verification = postJson(
            "$frameBase/api/videos/$frameCode/embed/captcha/verify",
            byseJson.writeValueAsString(
                mapOf(
                    "pow_token" to powToken,
                    "solution" to solution,
                    "fingerprint" to fingerprint,
                )
            ),
            sessionHeaders,
        )
        val captchaToken = verification.path("token").asText()
        if (captchaToken.isBlank()) throw IllegalStateException("Byse verification did not return a playback token")

        val playbackResponse = postJson(
            "$frameBase/api/videos/$frameCode/embed/playback",
            byseJson.writeValueAsString(mapOf("fingerprint" to fingerprint)),
            sessionHeaders + ("X-Captcha-Token" to captchaToken),
        )
        val sourceNodes = playbackResponse.path("playback").takeIf { it.isObject }?.let(::decryptBysePlayback)
            ?: playbackResponse.path("sources")
        if (!sourceNodes.isArray) throw IllegalStateException("Byse playback contained no sources")

        sourceNodes.mapNotNull { source ->
            val streamUrl = source.path("url").asText().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val sourceLabel = source.path("label").asText().ifBlank { name }
            val mimeType = source.path("mime_type").asText()
            val linkType = if (
                mimeType.contains("mpegurl", ignoreCase = true) ||
                streamUrl.contains(".m3u8", ignoreCase = true)
            ) ExtractorLinkType.M3U8 else INFER_TYPE
            newExtractorLink(name, sourceLabel, streamUrl, linkType) {
                this.referer = frameUrl
                this.headers = sessionHeaders
                quality = Regex("""\d{3,4}""").find(sourceLabel)?.value?.toIntOrNull()
                    ?: Qualities.Unknown.value
            }
        }.takeIf { it.isNotEmpty() }
    }.onFailure {
        ActivityLog.add("Byse extractor failed: " + it.javaClass.simpleName + " " + it.message.orEmpty())
    }.getOrNull()

    private data class ByseFingerprint(
        val token: String,
        val viewerId: String,
        val deviceId: String,
        val expiresAtMs: Long,
    )

    /** Matches the client fingerprint sent by the original DoraBash Byse extractor. */
    private fun clientInfoJson(userAgent: String): Map<String, Any> = mapOf(
        "user_agent" to userAgent,
        "architecture" to "x86",
        "bitness" to "64",
        "platform" to "Windows",
        "platform_version" to "19.0.0",
        "model" to "",
        "ua_full_version" to "156.0.0.0",
        "brand_full_versions" to listOf(mapOf("brand" to "Chromium", "version" to "156.0.0.0")),
        "pixel_ratio" to 1.5,
        "screen_width" to 1707,
        "screen_height" to 960,
        "color_depth" to 24,
        "languages" to listOf("en-US", "en"),
        "timezone" to "Asia/Calcutta",
        "hardware_concurrency" to 16,
        "device_memory" to 32,
        "touch_points" to 10,
        "webgl_vendor" to "Google Inc. (NVIDIA)",
        "webgl_renderer" to "ANGLE (NVIDIA, NVIDIA GeForce RTX 3050)",
        "canvas_hash" to "kAgqJEdOHUksGUIqOV1Lm8yTlNuN0VQM2EgcK3qPvCA",
        "audio_hash" to "MJveI3vpd34iGuvYDlAu2IULlxJjuY7ADfx6jWxQzGE",
        "webgl_params_hash" to "UKvLENYSEwiueaJhh0svJc442PKx-YIMoVhA3AVUZvI",
        "fonts_hash" to "Ald5rN-eDzq_1Hn7WcYP9MHallOy96y1K1Ce-23DqJY",
        "codecs_hash" to "qJye5DfMLC0co_nw835Vyx_VcUOEnA01Coov9OtwHZs",
        "media_devices" to "ai1ao1vi1",
        "pointer_type" to "fine,hover,touch",
        "extra" to mapOf("vendor" to "Google Inc.", "appVersion" to userAgent),
    )

    /** Share a Byse attestation across episodes for nine minutes, as the original provider does. */
    private suspend fun getFingerprint(apiBase: String): ByseFingerprint? {
        val now = System.currentTimeMillis()
        fingerprintCache[apiBase]?.takeIf { it.expiresAtMs > now }?.let { return it }

        val headers = mapOf("Accept" to "*/*")
        val challenge = postJson("$apiBase/api/videos/access/challenge", null, headers)
        val nonce = challenge.path("nonce").asText()
        val challengeId = challenge.path("challenge_id").asText()
        if (nonce.isBlank() || challengeId.isBlank()) return null

        val keyGenerator = KeyPairGenerator.getInstance("EC")
        keyGenerator.initialize(ECGenParameterSpec("secp256r1"))
        val keyPair = keyGenerator.generateKeyPair()
        val publicKey = keyPair.public as ECPublicKey
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keyPair.private)
        signer.update(nonce.toByteArray(StandardCharsets.UTF_8))
        val signature = encodeBase64Url(derSignatureToRaw(signer.sign()))
        val publicJwk = mapOf(
            "crv" to "P-256",
            "ext" to true,
            "key_ops" to listOf("verify"),
            "kty" to "EC",
            "x" to encodeBase64Url(publicKey.w.affineX.toFixed32()),
            "y" to encodeBase64Url(publicKey.w.affineY.toFixed32()),
        )
        val attestBody = mapOf(
            "viewer_id" to "",
            "device_id" to "",
            "challenge_id" to challengeId,
            "nonce" to nonce,
            "signature" to signature,
            "public_key" to publicJwk,
            "client" to clientInfoJson(BYSE_USER_AGENT),
            "storage" to emptyMap<String, String>(),
            "attributes" to mapOf("entropy" to "high"),
        )
        val attest = postJson(
            "$apiBase/api/videos/access/attest",
            byseJson.writeValueAsString(attestBody),
            headers,
        )
        val token = attest.path("token").asText()
        if (token.isBlank()) return null

        val fingerprint = ByseFingerprint(
            token = token,
            viewerId = attest.path("viewer_id").asText(),
            deviceId = attest.path("device_id").asText(),
            expiresAtMs = System.currentTimeMillis() + FINGERPRINT_TTL_MS,
        )
        fingerprintCache[apiBase] = fingerprint
        return fingerprint
    }

    private suspend fun postJson(url: String, body: String?, headers: Map<String, String>): JsonNode {
        val response = if (body == null) {
            app.post(url, headers = headers)
        } else {
            val requestBody = body.toRequestBody("application/json".toMediaTypeOrNull())
            app.post(url, headers = headers, requestBody = requestBody)
        }
        return byseJson.readTree(response.text)
    }

    private fun decryptBysePlayback(playback: JsonNode): JsonNode {
        val keyParts = playback.path("key_parts")
        val key = keyParts.takeIf { it.isArray }?.mapNotNull {
            runCatching { decodeBase64Url(it.asText()) }.getOrNull()?.takeIf { part -> part.size == 16 }
        }?.fold(ByteArray(0)) { acc, part -> acc + part }
            ?: throw IllegalStateException("Byse playback key was missing")
        if (key.size !in setOf(16, 24, 32)) throw IllegalStateException("Byse playback key had an invalid length")

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, decodeBase64Url(playback.path("iv").asText())),
        )
        val plain = cipher.doFinal(decodeBase64Url(playback.path("payload").asText()))
        val text = String(plain, StandardCharsets.UTF_8).removePrefix("\uFEFF")
        return byseJson.readTree(text).path("sources")
    }

    private suspend fun solveByseProof(nonce: String, difficulty: Int): String =
        withContext(Dispatchers.Default) {
            if (difficulty <= 0) return@withContext "0"
            val prefix = "$nonce:".toByteArray(Charsets.ISO_8859_1)
            for (counter in 0L..200_000_000L) {
                if (counter % 1024L == 0L) kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val suffix = counter.toString().toByteArray(Charsets.ISO_8859_1)
                val bytes = prefix + suffix
                if (leadingZeroBits(powHash(bytes)) >= difficulty) return@withContext counter.toString()
            }
            throw IllegalStateException("Byse proof-of-work did not complete")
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

    private fun decodeBase64Url(value: String): ByteArray {
        val standard = value.replace('-', '+').replace('_', '/')
        val padded = standard + "=".repeat((4 - standard.length % 4) % 4)
        return Base64.decode(padded, Base64.DEFAULT)
    }

    private fun encodeBase64Url(value: ByteArray): String =
        Base64.encodeToString(value, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

    private fun BigInteger.toFixed32(): ByteArray {
        val raw = toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else it }
        return ByteArray(32).also { raw.copyInto(it, 32 - raw.size) }
    }

    private fun derSignatureToRaw(der: ByteArray): ByteArray {
        var offset = 2
        fun readInteger(): ByteArray {
            offset++ // INTEGER tag
            var length = der[offset++].toInt() and 0xff
            if (length == 0x81) length = der[offset++].toInt() and 0xff
            var bytes = der.copyOfRange(offset, offset + length)
            offset += length
            if (bytes.size > 32 && bytes[0] == 0.toByte()) bytes = bytes.copyOfRange(1, bytes.size)
            return ByteArray(32).also { bytes.copyInto(it, 32 - bytes.size) }
        }
        return readInteger() + readInteger()
    }
    private companion object {
        const val FINGERPRINT_TTL_MS = 9 * 60_000L
        val fingerprintCache = ConcurrentHashMap<String, ByseFingerprint>()
    }
}

/** The second Byse domain registered by the original plugin. */
class ByseVepoin : ByseSX() {
    override var mainUrl = "https://bysevepoin.com"
}

/** Original Abyss host handler. */
class Abyass : ExtractorApi() {
    override val name = "Abyass"
    override var mainUrl = "https://abyssplayer.com"
    override val requiresReferer = true

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink>? = runCatching {
        val headers = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
            "Origin" to "https://playhydrax.com",
            "Referer" to "https://playhydrax.com/",
        )
        val document = app.get(url, headers = headers).document
        val scripts = document.select("script").joinToString("\n") { it.data() }
        val encoded = Regex("""const\s+datas\s*=\s*"([^"]*)"""")
            .find(scripts)?.groupValues?.get(1) ?: return null
        val payload = byseJson.writeValueAsString(mapOf("text" to encoded))
        val response = app.post(
            "https://enc-dec.app/api/dec-abyss",
            headers = mapOf("Content-Type" to "application/json"),
            requestBody = payload.toRequestBody("application/json".toMediaTypeOrNull()),
        )
        val decoded = byseJson.readTree(response.text)
        val sources = decoded.path("result").path("sources")
        if (!sources.isArray) return null
        sources.mapNotNull { source ->
            if (!source.path("status").asBoolean(true)) return@mapNotNull null
            val streamUrl = source.path("url").asText().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val sourceType = source.path("type").asText()
            val codec = source.path("codec").asText()
            newExtractorLink(name, "$name [$codec] $sourceType", streamUrl, INFER_TYPE) {
                this.referer = "https://playhydrax.com/"
                this.headers = mapOf("Referer" to "https://playhydrax.com/", "Origin" to "https://playhydrax.com")
                quality = Regex("""\d{3,4}""").find(sourceType)?.value?.toIntOrNull()
                    ?: Qualities.Unknown.value
            }
        }.takeIf { it.isNotEmpty() }
    }.onFailure {
        ActivityLog.add("Abyss extractor failed: " + it.javaClass.simpleName + " " + it.message.orEmpty())
    }.getOrNull()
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
