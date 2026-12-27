package com.astetris.nivalis

import android.content.Context
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File

object YtdlpEngine {

    private const val PREF_NAME = "nivalis_engine_prefs"
    private const val KEY_LAST_UPDATE = "ytdlp_last_update_ms"
    private const val UPDATE_INTERVAL_MS = 24L * 60L * 60L * 1000L

    @Volatile
    private var initialized = false

    @Synchronized
    fun ensureInitialized(context: Context) {
        if (initialized) return
        val appContext = context.applicationContext
        YoutubeDL.getInstance().init(appContext)
        FFmpeg.getInstance().init(appContext)
        Aria2c.getInstance().init(appContext)
        initialized = true
    }

    fun updateIfNeeded(context: Context, force: Boolean = false): String {
        val appContext = context.applicationContext
        ensureInitialized(appContext)
        val prefs = appContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_LAST_UPDATE, 0L)
        val now = System.currentTimeMillis()
        if (!force && now - last < UPDATE_INTERVAL_MS) {
            return "最新状態です"
        }
        val status = YoutubeDL.getInstance().updateYoutubeDL(appContext, YoutubeDL.UpdateChannel.NIGHTLY)
        prefs.edit().putLong(KEY_LAST_UPDATE, now).apply()
        return when (status) {
            YoutubeDL.UpdateStatus.DONE -> "yt-dlp を最新版へ更新しました"
            YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "yt-dlp はすでに最新版です"
            else -> "更新確認を完了しました"
        }
    }

    fun buildRequest(
        url: String,
        workDir: File,
        safeBaseName: String,
        outputFormat: OutputFormat
    ): YoutubeDLRequest {
        val request = YoutubeDLRequest(url)
        request.addOption("--no-mtime")
        request.addOption("--no-playlist")
        request.addOption("--restrict-filenames")
        request.addOption("-o", File(workDir, "$safeBaseName.%(ext)s").absolutePath)

        when (outputFormat) {
            OutputFormat.ORIGINAL -> {
                request.addOption("-f", "bestvideo[ext=mp4]+bestaudio[ext=m4a]/bestvideo+bestaudio/best")
                request.addOption("--merge-output-format", "mp4")
            }
            OutputFormat.MP3_AUDIO -> {
                request.addOption("-x")
                request.addOption("--audio-format", "mp3")
                request.addOption("--audio-quality", "0")
            }
            OutputFormat.M4A_AUDIO -> {
                request.addOption("-x")
                request.addOption("--audio-format", "m4a")
                request.addOption("--audio-quality", "0")
            }
        }
        return request
    }

    fun executeDownload(
        context: Context,
        processId: String,
        request: YoutubeDLRequest,
        onProgress: (percent: Int, statusLine: String) -> Unit
    ) {
        ensureInitialized(context)
        YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, line ->
            val pct = if (progress >= 0f) progress.toInt().coerceIn(0, 100) else -1
            val trimmed = line.trim()
            val msg = when {
                trimmed.contains("[ExtractAudio]") || trimmed.contains("[Merger]") || trimmed.contains("ffmpeg", ignoreCase = true) ->
                    "FFmpegで結合・変換中..."
                pct in 0..100 && etaInSeconds > 0 ->
                    "ダウンロード中: ${pct}% (残り約${etaInSeconds}秒)"
                pct in 0..100 ->
                    "ダウンロード中: ${pct}%"
                trimmed.isNotEmpty() ->
                    trimmed.take(60)
                else ->
                    "解析・取得中..."
            }
            onProgress(pct, msg)
        }
    }

    fun cancel(processId: String) {
        try {
            YoutubeDL.getInstance().destroyProcessById(processId)
        } catch (_: Exception) {
        }
    }
}
