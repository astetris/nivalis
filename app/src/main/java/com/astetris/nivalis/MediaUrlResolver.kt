package com.astetris.nivalis

import java.net.HttpURLConnection
import java.net.URL

data class ResolvedMedia(
    val finalUrl: String,
    val contentType: String,
    val contentLength: Long,
    val extension: String
)

object MediaUrlResolver {

    private val VIDEO_EXTENSIONS = setOf("mp4", "webm")
    private val AUDIO_EXTENSIONS = setOf("m4a", "mp3", "aac", "ogg", "wav")
    private val IGNORED_EXTENSIONS = setOf(
        "ts", "m4s", "js", "css", "png", "jpg", "jpeg", "gif", "webp", "svg",
        "ico", "woff", "woff2", "ttf", "html", "htm", "json", "xml", "vtt"
    )
    private val AD_HOST_PATTERNS = listOf(
        "unityads.unity3d.com",
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "adservice.google.",
        "adsrvr.org",
        "adnxs.com",
        "taboola.com",
        "outbrain.com",
        "criteo.com",
        "applovin.com",
        "ironsrc.com"
    )

    fun isAdUrl(url: String): Boolean {
        val lower = url.lowercase()
        return AD_HOST_PATTERNS.any { lower.contains(it) }
    }

    fun extractExtension(rawUrl: String): String {
        val clean = rawUrl.substringBefore('#').substringBefore('?')
        val dot = clean.lastIndexOf('.')
        if (dot == -1 || dot == clean.length - 1) return ""
        val ext = clean.substring(dot + 1).lowercase()
        return if (ext.length <= 5) ext else ""
    }

    fun detectMediaType(url: String, mimeType: String? = null): MediaType? {
        if (isAdUrl(url)) return null
        val ext = extractExtension(url)
        if (ext == "ts" || ext == "m4s") return null
        val ct = mimeType?.lowercase().orEmpty()
        val lowerUrl = url.lowercase()

        return when {
            ext == "m3u8" || ct.contains("mpegurl") -> MediaType.HLS_M3U8
            ext in AUDIO_EXTENSIONS || ct.startsWith("audio/") -> MediaType.AUDIO
            ext in VIDEO_EXTENSIONS || ct.startsWith("video/") -> MediaType.MP4
            lowerUrl.contains("mime=audio") || lowerUrl.contains("audio%2f") -> MediaType.AUDIO
            lowerUrl.contains("mime=video") || lowerUrl.contains("video%2f") -> MediaType.MP4
            else -> null
        }
    }

    /**
     * 拡張子がないURLでもRangeヘッダー付き・メディア系キーワードがある場合はプローブ対象にする
     */
    fun shouldProbeForMedia(url: String, headers: Map<String, String>): Boolean {
        if (isAdUrl(url)) return false
        val ext = extractExtension(url)
        if (ext in IGNORED_EXTENSIONS) return false
        val hasRange = headers.keys.any { it.equals("Range", ignoreCase = true) }
        if (hasRange) return true
        val lower = url.lowercase()
        return lower.contains("/video") || lower.contains("/media") || lower.contains("stream") || lower.contains("m3u8")
    }

    fun inferExtension(url: String, mimeType: String?, mediaType: MediaType): String {
        if (mediaType == MediaType.HLS_M3U8) return "ts"
        val ext = extractExtension(url)
        if (ext in VIDEO_EXTENSIONS || ext in AUDIO_EXTENSIONS) return ext

        val ct = mimeType?.lowercase().orEmpty()
        return when {
            ct.contains("webm") -> "webm"
            ct.contains("mp4") && ct.startsWith("audio/") -> "m4a"
            ct.contains("mpeg") && ct.startsWith("audio/") -> "mp3"
            ct.contains("aac") -> "aac"
            ct.contains("ogg") -> "ogg"
            ct.contains("wav") -> "wav"
            mediaType == MediaType.AUDIO -> "m4a"
            else -> "mp4"
        }
    }

    fun resolveWithRetry(
        startUrl: String,
        headers: Map<String, String> = emptyMap(),
        cookie: String? = null,
        maxRedirects: Int = 5,
        maxRetries: Int = 2,
        retryDelayMs: Long = 800L
    ): ResolvedMedia? {
        repeat(maxRetries + 1) { attempt ->
            try {
                return resolveOnce(startUrl, headers, cookie, maxRedirects)
            } catch (_: Exception) {
                if (attempt < maxRetries) {
                    try {
                        Thread.sleep(retryDelayMs * (attempt + 1))
                    } catch (_: InterruptedException) {
                        return null
                    }
                }
            }
        }
        return null
    }

    private fun resolveOnce(
        startUrl: String,
        headers: Map<String, String>,
        cookie: String?,
        maxRedirects: Int
    ): ResolvedMedia {
        var currentUrl = startUrl
        var redirects = 0

        while (redirects <= maxRedirects) {
            val result = probeUrl(currentUrl, "HEAD", headers, cookie)
                ?: probeUrl(currentUrl, "GET", headers + ("Range" to "bytes=0-0"), cookie)
                ?: break

            if (result.redirectLocation != null) {
                currentUrl = URL(URL(currentUrl), result.redirectLocation).toString()
                redirects++
                continue
            }

            return ResolvedMedia(
                finalUrl = currentUrl,
                contentType = result.contentType,
                contentLength = result.contentLength,
                extension = extractExtension(currentUrl)
            )
        }

        return ResolvedMedia(
            finalUrl = currentUrl,
            contentType = "",
            contentLength = -1L,
            extension = extractExtension(currentUrl)
        )
    }

    private data class ProbeResult(
        val redirectLocation: String?,
        val contentType: String,
        val contentLength: Long
    )

    private fun probeUrl(
        url: String,
        method: String,
        headers: Map<String, String>,
        cookie: String?
    ): ProbeResult? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            requestMethod = method
            connectTimeout = 8_000
            readTimeout = 8_000
            headers.forEach { (k, v) ->
                if (!k.equals("Range", ignoreCase = true) || method == "GET") {
                    setRequestProperty(k, v)
                }
            }
            if (!cookie.isNullOrBlank()) {
                setRequestProperty("Cookie", cookie)
            }
        }
        return try {
            val code = conn.responseCode
            when {
                code in 300..399 -> ProbeResult(conn.getHeaderField("Location"), "", -1L)
                code in 200..299 -> ProbeResult(null, conn.contentType.orEmpty(), conn.contentLengthLong)
                method == "HEAD" && (code == 403 || code == 405 || code == 501) -> null
                else -> ProbeResult(null, conn.contentType.orEmpty(), conn.contentLengthLong)
            }
        } finally {
            conn.disconnect()
        }
    }
}
