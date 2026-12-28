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
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlin.random.Random
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody

private const val BYSE_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 10; TX6s) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"

private val byseJson by lazy { jacksonObjectMapper() }

/** The original DoraBash Byse embed protocol, including its signed challenge and encrypted playback. */
open class ByseSX : ExtractorApi() {
    override var name = "Byse"
    override var mainUrl = "https://byse.sx"
    override val requiresReferer = true

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink>? = runCatching {
        val initialUri = URI(url)
        val initialHost = initialUri.host.orEmpty()
        val finalUrl = if (initialHost in REDIRECT_HOSTS) {
            url.replaceFirst(initialHost, "streamlyplayero.online")
        } else {
            url
        }
        val uri = URI(finalUrl)
        val embedCode = uri.path.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
            ?: return null
        val origin = uri.scheme + "://" + uri.authority
        val headers = mutableMapOf(
            "User-Agent" to BYSE_USER_AGENT,
            "Referer" to "$origin/",
            "Origin" to origin,
        )

        // DoraBash first uses the regular details endpoint, then the embed variant.
        var detailsPrefix = ""
        var details = getJson("$origin/api/videos/$embedCode/details", headers)
        if (details == null || details.path("embed_frame_url").asText().isBlank()) {
            detailsPrefix = "embed/"
            details = getJson("$origin/api/videos/$embedCode/embed/details", headers)
        }
        if (details == null) throw IllegalStateException("Byse details response was empty")

        val embedFrameUrl = details.path("embed_frame_url").asText()
        val frameBase: String
        val frameCode: String
        if (embedFrameUrl.isNotBlank()) {
            val frameUri = URI(embedFrameUrl)
            frameBase = frameUri.scheme + "://" + frameUri.authority
            frameCode = frameUri.path.trimEnd('/').substringAfterLast('/').ifBlank { embedCode }

            val parentUrl = referer?.takeIf { it.isNotBlank() } ?: finalUrl
            val parentHost = runCatching { URI(parentUrl).host }.getOrNull().orEmpty()
            headers["Referer"] = "$frameBase/"
            headers["Origin"] = frameBase
            headers["X-Embed-Parent"] = finalUrl
            headers["X-Embed-Origin"] = parentHost
            headers["X-Embed-Referer"] = parentUrl
        } else {
            frameBase = origin
            frameCode = embedCode
        }

        // The host can disable its extra challenge. Keep the ordinary fingerprint path in that case.
        val settings = getJson(
            "$frameBase/api/videos/$frameCode/" + detailsPrefix + "settings",
            headers,
        )
        val initialFingerprint = createInitialFingerprint()
        headers["Cookie"] =
            "byse_viewer_id=" + initialFingerprint.viewerId +
                "; byse_device_id=" + initialFingerprint.deviceId
        var fingerprint = initialFingerprint.asPayload()

        if (settings?.path("captcha_required")?.asBoolean(false) == true) {
            val challenge = postJson("$frameBase/api/videos/access/challenge", null, headers)
            val nonce = challenge.path("nonce").asText()
            val challengeId = challenge.path("challenge_id").asText()
            if (nonce.isBlank() || challengeId.isBlank()) {
                throw IllegalStateException("Byse did not return an access challenge")
            }

            val attest = postJson(
                "$frameBase/api/videos/access/attest",
                byseJson.writeValueAsString(buildAttestationBody(challenge)),
                headers,
            )
            val token = attest.path("token").asText()
            // DoraBash keeps the local fingerprint if the optional attestation response is incomplete.
            if (token.isNotBlank()) {
                fingerprint = mapOf(
                    "token" to token,
                    "viewer_id" to attest.path("viewer_id").asText(),
                    "device_id" to attest.path("device_id").asText(),
                    "confidence" to attest.path("confidence").asDouble(1.0),
                )
            }
        }

        val captcha = postJson(
            "$frameBase/api/videos/$frameCode/" + detailsPrefix + "captcha",
            byseJson.writeValueAsString(mapOf("fingerprint" to fingerprint)),
            headers,
        )
        val powNonce = captcha.path("pow_nonce").asText()
        val powDifficulty = captcha.path("pow_difficulty").asInt()
        val powToken = captcha.path("pow_token").asText()
        if (powNonce.isNotBlank() && powToken.isNotBlank()) {
            val solution = solveByseProof(powNonce, powDifficulty)
                ?: throw IllegalStateException("Byse proof-of-work did not complete")
            val verification = postJson(
                "$frameBase/api/videos/$frameCode/" + detailsPrefix + "captcha/verify",
                byseJson.writeValueAsString(
                    mapOf(
                        "pow_token" to powToken,
                        "solution" to solution,
                        "fingerprint" to fingerprint,
                    )
                ),
                headers,
            )
            val captchaToken = verification.path("token").asText()
            if (captchaToken.isNotBlank()) headers["X-Captcha-Token"] = captchaToken
        } else if (settings?.path("captcha_required")?.asBoolean(false) == true) {
            throw IllegalStateException("Byse did not return a proof-of-work challenge")
        }

        val playbackResponse = postJson(
            "$frameBase/api/videos/$frameCode/" + detailsPrefix + "playback",
            byseJson.writeValueAsString(mapOf("fingerprint" to fingerprint)),
            headers,
        )
        val directSources = playbackResponse.path("sources")
        val sourceNodes = if (directSources.isArray && !directSources.isEmpty) {
            directSources
        } else {
            val encryptedPlayback = playbackResponse.path("playback")
            if (!encryptedPlayback.isObject) {
                throw IllegalStateException("Byse playback contained no sources")
            }
            decryptBysePlayback(encryptedPlayback)
        }
        if (!sourceNodes.isArray) throw IllegalStateException("Byse playback contained no sources")

        sourceNodes.mapNotNull { source ->
            val streamUrl = source.path("url").asText().takeIf { it.isNotBlank() } ?: return@mapNotNull null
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
                this.referer = "$frameBase/"
                this.headers = headers
                quality = Regex("""\d{3,4}""")
                    .find("$sourceQuality $sourceLabel")?.value?.toIntOrNull()
                    ?: source.path("height").asInt(Qualities.Unknown.value)
            }
        }.takeIf { it.isNotEmpty() }
    }.onFailure {
        ActivityLog.add("Byse extractor failed: " + it.javaClass.simpleName + " " + it.message.orEmpty())
    }.getOrNull()

    private data class ByseFingerprint(
        val token: String,
        val viewerId: String,
        val deviceId: String,
        val confidence: Double,
    ) {
        fun asPayload(): Map<String, Any> = mapOf(
            "token" to token,
            "viewer_id" to viewerId,
            "device_id" to deviceId,
            "confidence" to confidence,
        )
    }

    /** DoraBash's local ten-minute viewer/device fingerprint. */
    private fun createInitialFingerprint(): ByseFingerprint {
        fun randomId(): String = buildString {
            repeat(16) {
                append(Random.Default.nextInt(0, 256).toString(16).padStart(2, '0'))
            }
        }

        val viewerId = randomId()
        val deviceId = randomId()
        val confidence = Math.rint(Random.Default.nextDouble(0.83, 0.94) * 100.0) / 100.0
        val issuedAt = System.currentTimeMillis() / 1000
        val fingerprintJson =
            """{"viewer_id":"$viewerId","device_id":"$deviceId","confidence":$confidence,"iat":$issuedAt,"exp":""" +
                (issuedAt + 600) + "}"
        val encoded = encodeBase64Url(fingerprintJson.toByteArray(StandardCharsets.UTF_8))
        val signature = encodeBase64Url(
            MessageDigest.getInstance("SHA-256").digest(encoded.toByteArray(StandardCharsets.UTF_8))
        )
        return ByseFingerprint("$encoded.$signature", viewerId, deviceId, confidence)
    }

    /** The original Android client profile and per-attestation hashes used by Byse. */
    private fun clientInfoJson(): Map<String, Any> {
        val r = Random.Default.nextDouble()
        val userAgent = BYSE_USER_AGENT
        val appVersion =
            "5.0 (Linux; Android 10; TX6s) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"
        fun hash(value: Double): String = encodeBase64Url(
            MessageDigest.getInstance("SHA-256")
                .digest(value.toString().toByteArray(StandardCharsets.UTF_8))
        )
        return mapOf(
            "user_agent" to userAgent,
            "architecture" to "arm",
            "bitness" to "32",
            "platform" to "Android",
            "platform_version" to "10.0.0",
            "model" to "TX6s",
            "ua_full_version" to "137.0.7337.0",
            "brand_full_versions" to listOf(mapOf("brand" to "Chromium", "version" to "137.0.7337.0")),
            "pixel_ratio" to 1,
            "screen_width" to 1280,
            "screen_height" to 720,
            "color_depth" to 24,
            "languages" to listOf("en-US"),
            "timezone" to "America/New_York",
            "hardware_concurrency" to 4,
            "device_memory" to 2,
            "touch_points" to 1,
            "webgl_vendor" to "Google Inc. (ARM)",
            "webgl_renderer" to "ANGLE (ARM, Mali-G31 MP2, OpenGL ES 3.2)",
            "canvas_hash" to hash(r),
            "audio_hash" to hash(r + 1.0),
            "webgl_params_hash" to hash(r + 2.0),
            "fonts_hash" to hash(r + 3.0),
            "codecs_hash" to hash(r + 4.0),
            "media_devices" to "ai1ao1vi4",
            "pointer_type" to "coarse",
            "extra" to mapOf("vendor" to "Google Inc.", "appVersion" to appVersion),
        )
    }

    /** Create the signed P-256 challenge response expected by Byse. */
    private fun buildAttestationBody(challenge: JsonNode): Map<String, Any> {
        val keyGenerator = KeyPairGenerator.getInstance("EC")
        keyGenerator.initialize(ECGenParameterSpec("secp256r1"))
        val keyPair = keyGenerator.generateKeyPair()
        val publicKey = keyPair.public as ECPublicKey
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keyPair.private)
        val nonce = challenge.path("nonce").asText()
        signer.update(nonce.toByteArray(StandardCharsets.UTF_8))
        val publicJwk = mapOf(
            "crv" to "P-256",
            "ext" to true,
            "key_ops" to listOf("verify"),
            "kty" to "EC",
            "x" to encodeBase64Url(publicKey.w.affineX.toFixed32()),
            "y" to encodeBase64Url(publicKey.w.affineY.toFixed32()),
        )
        return mapOf(
            "viewer_id" to "",
            "device_id" to "",
            "challenge_id" to challenge.path("challenge_id").asText(),
            "nonce" to nonce,
            "signature" to encodeBase64Url(derSignatureToRaw(signer.sign())),
            "public_key" to publicJwk,
            "client" to clientInfoJson(),
            "storage" to emptyMap<String, String>(),
            "attributes" to mapOf("entropy" to "high"),
        )
    }

    private suspend fun getJson(url: String, headers: Map<String, String>): JsonNode? =
        runCatching { byseJson.readTree(app.get(url, headers = headers).text) }.getOrNull()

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
        if (!keyParts.isArray || keyParts.isEmpty) {
            throw IllegalStateException("Byse playback key was missing")
        }
        val version = playback.path("version").asInt(0)
        val encodedParts = if (version > 0) {
            val first = version - 1
            val last = keyParts.size() - version
            if (first !in 0 until keyParts.size() || last !in 0 until keyParts.size()) {
                throw IllegalStateException("Byse playback key version was invalid")
            }
            listOf(keyParts[first], keyParts[last])
        } else {
            keyParts.toList()
        }
        val key = encodedParts.fold(ByteArray(0)) { acc, part ->
            acc + decodeBase64Url(part.asText())
        }
        if (key.size !in setOf(16, 24, 32)) {
            throw IllegalStateException("Byse playback key had an invalid length")
        }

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

    /** Mirrors the original's bounded twenty-second proof-of-work attempt. */
    private suspend fun solveByseProof(nonce: String, difficulty: Int): String? =
        withContext(Dispatchers.Default) {
            if (difficulty <= 0) return@withContext "0"
            val prefix = "$nonce:".toByteArray(Charsets.US_ASCII)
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
        val REDIRECT_HOSTS = setOf("boosteradx.online", "byse.sx", "streamlyplayer.online")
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
