package com.astetris.nivalis

import java.io.File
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

    /**
     * MSE/DASHの分割チャンクURL（単体では再生できない断片）を除外
     */
    fun isChunkedFragmentUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("range=") || lower.contains("&sq=") || lower.contains("?sq=")
    }

    fun extractExtension(rawUrl: String): String {
        val clean = rawUrl.substringBefore('#').substringBefore('?')
        val dot = clean.lastIndexOf('.')
        if (dot == -1 || dot == clean.length - 1) return ""
        val ext = clean.substring(dot + 1).lowercase()
        return if (ext.length <= 5) ext else ""
    }

    fun detectMediaType(url: String, mimeType: String? = null): MediaType? {
        if (isAdUrl(url) || isChunkedFragmentUrl(url)) return null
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

    fun shouldProbeForMedia(url: String, headers: Map<String, String>): Boolean {
        if (isAdUrl(url) || isChunkedFragmentUrl(url)) return false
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

    /**
     * ダウンロード済みファイルの先頭バイトを検査し、HTML/JSONならエラー理由を返す
     */
    fun validateDownloadedHeader(file: File): String? {
        if (!file.exists() || file.length() < 64L) {
            return "ファイルが空または極端に小さいため再生できません"
        }
        val head = ByteArray(256)
        val read = file.inputStream().use { it.read(head) }
        if (read <= 0) return "ファイルの中身を読み取れませんでした"

        val ascii = String(head, 0, read, Charsets.US_ASCII).trimStart().lowercase()
        if (ascii.startsWith("<!doctype") || ascii.startsWith("<html") || ascii.startsWith("<head") || ascii.startsWith("<?xml")) {
            return "動画データではなくWebページ(HTML/XML)が返されました（ログイン・アクセス制限の可能性があります）"
        }
        if (ascii.startsWith("{") && ascii.contains("\"")) {
            return "動画データではなくJSON応答が返されました"
        }
        return null
    }

    /**
     * 先頭マジックバイトから実際のコンテナ拡張子を推定
     */
    fun detectActualExtension(file: File, fallbackExt: String): String {
        val head = ByteArray(16)
        val read = try {
            file.inputStream().use { it.read(head) }
        } catch (_: Exception) {
            0
        }
        if (read >= 12 && head[4] == 'f'.code.toByte() && head[5] == 't'.code.toByte() &&
            head[6] == 'y'.code.toByte() && head[7] == 'p'.code.toByte()
        ) {
            val brand = String(head, 8, 4, Charsets.US_ASCII).lowercase()
            return if (brand.startsWith("m4a")) "m4a" else if (fallbackExt == "m4a") "m4a" else "mp4"
        }
        if (read >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
            head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte()
        ) {
            return "webm"
        }
        if (read >= 3 && head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()) {
            return "mp3"
        }
        if (read >= 2 && head[0] == 0xFF.toByte() && (head[1].toInt() and 0xE0) == 0xE0) {
            val layer = (head[1].toInt() shr 1) and 0x03
            return if (layer == 0) "aac" else "mp3"
        }
        if (read >= 4 && head[0] == 'O'.code.toByte() && head[1] == 'g'.code.toByte() &&
            head[2] == 'g'.code.toByte() && head[3] == 'S'.code.toByte()
        ) {
            return "ogg"
        }
        if (read >= 4 && head[0] == 'R'.code.toByte() && head[1] == 'I'.code.toByte() &&
            head[2] == 'F'.code.toByte() && head[3] == 'F'.code.toByte()
        ) {
            return "wav"
        }
        if (read >= 1 && head[0] == 0x47.toByte()) {
            return "ts"
        }
        return fallbackExt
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
