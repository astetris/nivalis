package com.astetris.nivalis

import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI

class EncryptedStreamException(message: String) : Exception(message)

data class HlsPlaylistResult(
    val initSegmentUrl: String?,
    val segmentUrls: List<String>,
    val isFmp4: Boolean
)

object HlsHelper {

    fun resolvePlaylist(
        playlistUrl: String,
        headers: Map<String, String>,
        cookie: String?,
        client: OkHttpClient,
        depth: Int = 0
    ): HlsPlaylistResult {
        if (depth > 3) throw IllegalStateException("HLSプレイリストの階層が深すぎます")

        val body = fetchTextWithRetry(playlistUrl, headers, cookie, client)
        val lines = body.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()

        if (!lines.any { it.startsWith("#EXTM3U") }) {
            throw IllegalStateException("有効なHLSプレイリスト(.m3u8)ではありません")
        }

        // DRM / 暗号化ストリームは非対応として除外
        val hasEncryption = lines.any { line ->
            line.startsWith("#EXT-X-KEY") && !line.contains("METHOD=NONE", ignoreCase = true)
        }
        if (hasEncryption) {
            throw EncryptedStreamException("暗号化・DRM保護されたHLSストリームには対応していません")
        }

        // マスタープレイリストの場合は最高帯域のバリアントを選択
        if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) {
            var bestBandwidth = -1L
            var bestVariantUrl: String? = null
            var i = 0
            while (i < lines.size) {
                val line = lines[i]
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    val bwRegex = Regex("""BANDWIDTH=(\d+)""")
                    val bw = bwRegex.find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                    var j = i + 1
                    while (j < lines.size && lines[j].startsWith("#")) j++
                    if (j < lines.size && bw >= bestBandwidth) {
                        bestBandwidth = bw
                        bestVariantUrl = resolveRelativeUrl(playlistUrl, lines[j])
                    }
                    i = j
                }
                i++
            }
            val nextUrl = bestVariantUrl ?: throw IllegalStateException("有効なHLSバリアントが見つかりません")
            return resolvePlaylist(nextUrl, headers, cookie, client, depth + 1)
        }

        // fMP4用の初期化セグメント(#EXT-X-MAP:URI="...")を取得
        var initSegmentUrl: String? = null
        val mapUriRegex = Regex("""URI="([^"]+)"""")
        for (line in lines) {
            if (line.startsWith("#EXT-X-MAP")) {
                val uri = mapUriRegex.find(line)?.groupValues?.getOrNull(1)
                if (!uri.isNullOrBlank()) {
                    initSegmentUrl = resolveRelativeUrl(playlistUrl, uri)
                    break
                }
            }
        }

        val segments = mutableListOf<String>()
        for (line in lines) {
            if (!line.startsWith("#")) {
                segments.add(resolveRelativeUrl(playlistUrl, line))
            }
        }
        if (segments.isEmpty()) {
            throw IllegalStateException("HLSセグメントが見つかりませんでした")
        }

        val firstClean = segments.first().substringBefore("?").lowercase()
        val isFmp4 = initSegmentUrl != null || firstClean.endsWith(".m4s") || firstClean.endsWith(".mp4")

        return HlsPlaylistResult(
            initSegmentUrl = initSegmentUrl,
            segmentUrls = segments,
            isFmp4 = isFmp4
        )
    }

    private fun fetchTextWithRetry(
        url: String,
        headers: Map<String, String>,
        cookie: String?,
        client: OkHttpClient,
        maxRetries: Int = 2
    ): String {
        var lastError: Exception? = null
        repeat(maxRetries + 1) { attempt ->
            try {
                return fetchText(url, headers, cookie, client)
            } catch (e: Exception) {
                lastError = e
                if (attempt < maxRetries) {
                    Thread.sleep(700L * (attempt + 1))
                }
            }
        }
        throw lastError ?: IllegalStateException("HLS取得に失敗しました")
    }

    private fun fetchText(
        url: String,
        headers: Map<String, String>,
        cookie: String?,
        client: OkHttpClient
    ): String {
        val reqBuilder = Request.Builder().url(url)
        headers.forEach { (k, v) ->
            if (!k.equals("Range", ignoreCase = true)) {
                reqBuilder.header(k, v)
            }
        }
        if (!cookie.isNullOrBlank()) {
            reqBuilder.header("Cookie", cookie)
        }
        client.newCall(reqBuilder.build()).execute().use { res ->
            if (!res.isSuccessful) {
                throw IllegalStateException("HLS取得エラー: HTTP ${res.code}")
            }
            return res.body?.string() ?: ""
        }
    }

    private fun resolveRelativeUrl(baseUrl: String, relative: String): String {
        return try {
            URI(baseUrl).resolve(relative).toString()
        } catch (_: Exception) {
            relative
        }
    }
}
