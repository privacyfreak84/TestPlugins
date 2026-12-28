package com.dorastream

import com.fasterxml.jackson.databind.JsonNode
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
        headers["X-Embed-Parent"] = url
        headers["X-Embed-Origin"] = uri.host.orEmpty()
        headers["X-Embed-Referer"] = referer?.takeIf { it.isNotBlank() } ?: url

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
 * Abyss player. The apex domain can time out on networks where its player subdomain works.
 * Normalize short links and apex URLs to the player host before requesting the page.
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
        val playerOrigin = "https://" + playerHost
        val pageHeaders = mapOf(
            "User-Agent" to ABYSS_USER_AGENT,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Referer" to (referer?.takeIf { it.isNotBlank() } ?: url),
            "Origin" to playerOrigin,
        )

        val pageResponse = app.get(pageUrl, headers = pageHeaders)
        if (pageResponse.code !in 200..299) {
            throw IllegalStateException("Abyss player page HTTP " + pageResponse.code + " on " + playerHost)
        }
        val document = pageResponse.document
        val scripts = document.select("script").joinToString("\n") { it.data() }
        val encoded = Regex("""(?:const|var)\s+datas\s*=\s*"([^"]+)"""")
            .find(scripts)?.groupValues?.get(1)
            ?: throw IllegalStateException("Abyss player page did not contain its datas payload")

        val decryptResponse = app.post(
            "https://enc-dec.app/api/dec-abyss",
            headers = mapOf(
                "User-Agent" to ABYSS_USER_AGENT,
                "Accept" to "application/json",
            ),
            requestBody = byseJson.writeValueAsString(mapOf("text" to encoded))
                .toRequestBody("application/json".toMediaTypeOrNull()),
        )
        if (decryptResponse.code !in 200..299) {
            throw IllegalStateException("Abyss decrypt API HTTP " + decryptResponse.code)
        }
        val decoded = runCatching { byseJson.readTree(decryptResponse.text) }.getOrElse {
            throw IllegalStateException("Abyss decrypt API returned non-JSON", it)
        }
        val result = decoded.path("result")
        if (decoded.path("status").asInt(-1) != 200 || result.isMissingNode || result.isNull) {
            val detail = decoded.path("error").asText()
            throw IllegalStateException("Abyss decrypt API rejected payload: " + detail.take(120))
        }
        val sources = result.path("sources")
        if (!sources.isArray) {
            throw IllegalStateException("Abyss decrypt response contained no sources")
        }

        sources.mapNotNull { source ->
            if (!source.path("status").asBoolean(true)) return@mapNotNull null
            val streamUrl = source.path("url").asText().takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val sourceType = source.path("type").asText()
            val codec = source.path("codec").asText()
            newExtractorLink(name, name + " [" + codec + "] " + sourceType, streamUrl, INFER_TYPE) {
                this.referer = pageUrl
                this.headers = mapOf(
                    "User-Agent" to ABYSS_USER_AGENT,
                    "Referer" to pageUrl,
                    "Origin" to playerOrigin,
                )
                quality = Regex("""\d{3,4}""").find(sourceType)?.value?.toIntOrNull()
                    ?: Qualities.Unknown.value
            }
        }.takeIf { it.isNotEmpty() }
    }.onFailure {
        val host = runCatching { URI(url).host }.getOrNull().orEmpty()
        ActivityLog.add("Abyss input=" + host + " failed: " + it.javaClass.simpleName + " " + it.message.orEmpty())
    }.getOrNull()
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
