package com.astetris.nivalis

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class DownloadService : Service() {

    companion object {
        const val ACTION_START = "com.astetris.nivalis.ACTION_START"
        const val ACTION_CANCEL = "com.astetris.nivalis.ACTION_CANCEL"
        const val EXTRA_TASK_ID = "task_id"
        private const val CHANNEL_ID = "nivalis_download_channel"
        private const val NOTIF_ID = 1001

        fun startTask(context: Context, taskId: String) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TASK_ID, taskId)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun cancelTask(context: Context, taskId: String) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_CANCEL
                putExtra(EXTRA_TASK_ID, taskId)
            }
            context.startService(intent)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val taskId = intent?.getStringExtra(EXTRA_TASK_ID)
        when (intent?.action) {
            ACTION_START -> {
                if (taskId != null) {
                    val task = DownloadStateHolder.getTask(taskId)
                    if (task != null) {
                        promoteToForeground("ダウンロード準備中...", 0, true)
                        launchDownload(task)
                    }
                }
            }
            ACTION_CANCEL -> {
                if (taskId != null) {
                    activeJobs.remove(taskId)?.cancel()
                    DownloadStateHolder.updateTask(taskId) {
                        it.copy(status = DownloadStatus.CANCELED, message = "中止しました")
                    }
                    checkStopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun launchDownload(task: DownloadTask) {
        val job = serviceScope.launch {
            val tempFiles = mutableListOf<File>()
            try {
                DownloadStateHolder.updateTask(task.id) {
                    it.copy(status = DownloadStatus.DOWNLOADING, progress = 0, message = "URL解析・接続中...")
                }

                val resolved = MediaUrlResolver.resolveWithRetry(
                    startUrl = task.media.url,
                    headers = task.media.headers,
                    cookie = task.media.cookie
                )
                val effectiveUrl = resolved?.finalUrl ?: task.media.url
                val effectiveMime = resolved?.contentType?.ifBlank { task.media.mimeType } ?: task.media.mimeType
                val effectiveType = MediaUrlResolver.detectMediaType(effectiveUrl, effectiveMime) ?: task.media.type
                val resolvedTask = task.copy(
                    media = task.media.copy(
                        url = effectiveUrl,
                        type = effectiveType,
                        mimeType = effectiveMime
                    )
                )

                val safeBaseName = FileManagerHelper.sanitizeFileName(resolvedTask.fileName)
                val initialExt = MediaUrlResolver.inferExtension(effectiveUrl, effectiveMime, effectiveType)

                // まずキャッシュに安全に取得してフォーマットを検証
                val rawFile = File(cacheDir, "raw_${resolvedTask.id}.$initialExt").also { tempFiles.add(it) }
                var isHlsFmp4 = false

                if (resolvedTask.media.type == MediaType.HLS_M3U8) {
                    isHlsFmp4 = downloadHls(resolvedTask, rawFile)
                } else {
                    downloadDirectWithRetry(resolvedTask, rawFile)
                }

                // HTMLエラー応答や極小の破損ファイルでないかチェック
                val headerErr = MediaUrlResolver.validateDownloadedHeader(rawFile)
                if (headerErr != null) {
                    throw IllegalStateException(headerErr)
                }

                val actualExt = if (resolvedTask.media.type == MediaType.HLS_M3U8 && isHlsFmp4) {
                    "mp4"
                } else {
                    MediaUrlResolver.detectActualExtension(rawFile, initialExt)
                }

                // TS形式はそのままではAndroid標準プレイヤーで再生できないためMP4へ無劣化リマックス
                val readySourceFile: File
                val readySourceExt: String
                if (actualExt == "ts") {
                    DownloadStateHolder.updateTask(resolvedTask.id) {
                        it.copy(status = DownloadStatus.CONVERTING, progress = 100, message = "MP4形式へ最適化中...")
                    }
                    updateNotification("MP4へ変換中: ${resolvedTask.fileName}", 100, true)
                    val remuxed = File(cacheDir, "remux_${resolvedTask.id}.mp4").also { tempFiles.add(it) }
                    if (MediaExtractorHelper.remuxToMp4(rawFile, remuxed) && MediaExtractorHelper.verifyPlayable(remuxed)) {
                        readySourceFile = remuxed
                        readySourceExt = "mp4"
                    } else {
                        readySourceFile = rawFile
                        readySourceExt = "ts"
                    }
                } else {
                    readySourceFile = rawFile
                    readySourceExt = actualExt
                }

                val finalFile = when {
                    resolvedTask.outputFormat == OutputFormat.M4A_AUDIO && readySourceExt != "m4a" -> {
                        DownloadStateHolder.updateTask(resolvedTask.id) {
                            it.copy(status = DownloadStatus.CONVERTING, progress = 100, message = "M4A音声を抽出中...")
                        }
                        updateNotification("M4A変換中: ${resolvedTask.fileName}", 100, true)
                        val m4aOut = FileManagerHelper.uniqueFile(resolvedTask.targetDir, safeBaseName, "m4a")
                        val ok = MediaExtractorHelper.extractM4aAudio(readySourceFile, m4aOut)
                        if (!ok || !MediaExtractorHelper.verifyPlayable(m4aOut)) {
                            m4aOut.delete()
                            throw IllegalStateException("M4A抽出に失敗しました（音声が非対応コーデックの可能性があります。MP3をお試しください）")
                        }
                        m4aOut
                    }
                    resolvedTask.outputFormat == OutputFormat.MP3_AUDIO && readySourceExt != "mp3" -> {
                        DownloadStateHolder.updateTask(resolvedTask.id) {
                            it.copy(status = DownloadStatus.CONVERTING, progress = 100, message = "MP3へ変換中（少し時間がかかります）...")
                        }
                        updateNotification("MP3変換中: ${resolvedTask.fileName}", 100, true)
                        val mp3Out = FileManagerHelper.uniqueFile(resolvedTask.targetDir, safeBaseName, "mp3")
                        val ok = MediaExtractorHelper.extractMp3Audio(readySourceFile, mp3Out, cacheDir)
                        if (!ok) {
                            mp3Out.delete()
                            throw IllegalStateException("MP3変換に失敗しました（音声トラックが見つからないか非対応形式です）")
                        }
                        mp3Out
                    }
                    else -> {
                        val dest = FileManagerHelper.uniqueFile(resolvedTask.targetDir, safeBaseName, readySourceExt)
                        readySourceFile.copyTo(dest, overwrite = true)
                        if (!MediaExtractorHelper.verifyPlayable(dest)) {
                            dest.delete()
                            throw IllegalStateException("取得したファイルが再生可能な形式ではありませんでした（分割断片・暗号化ストリームの可能性があります）")
                        }
                        dest
                    }
                }

                DownloadStateHolder.updateTask(resolvedTask.id) {
                    it.copy(message = "端末フォルダへ保存中...")
                }
                val exported = FileManagerHelper.exportToMediaStore(applicationContext, finalFile)
                val savedNote = if (exported) "（端末に保存済）" else "（アプリ内に保存）"

                DownloadStateHolder.updateTask(resolvedTask.id) {
                    it.copy(
                        status = DownloadStatus.COMPLETED,
                        progress = 100,
                        message = "完了: ${finalFile.name} $savedNote",
                        outputFilePath = finalFile.absolutePath
                    )
                }
            } catch (e: CancellationException) {
                DownloadStateHolder.updateTask(task.id) {
                    it.copy(status = DownloadStatus.CANCELED, message = "中止しました")
                }
            } catch (e: Exception) {
                DownloadStateHolder.updateTask(task.id) {
                    it.copy(
                        status = DownloadStatus.FAILED,
                        message = e.message ?: "ダウンロードに失敗しました"
                    )
                }
            } finally {
                tempFiles.forEach { it.delete() }
                activeJobs.remove(task.id)
                checkStopSelf()
            }
        }
        activeJobs[task.id] = job
    }

    private suspend fun downloadDirectWithRetry(task: DownloadTask, dest: File, maxRetries: Int = 2) {
        var lastError: Exception? = null
        for (attempt in 0..maxRetries) {
            if (!serviceScope.isActive) throw CancellationException()
            try {
                downloadDirect(task, dest)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (dest.exists()) dest.delete()
                if (attempt < maxRetries) {
                    DownloadStateHolder.updateTask(task.id) {
                        it.copy(message = "再試行中 (${attempt + 1}/${maxRetries})...")
                    }
                    delay(1000L * (attempt + 1))
                }
            }
        }
        throw lastError ?: IllegalStateException("ダウンロードに失敗しました")
    }

    private suspend fun downloadDirect(task: DownloadTask, dest: File) {
        val reqBuilder = Request.Builder().url(task.media.url)
        task.media.headers.forEach { (k, v) ->
            if (!k.equals("Range", ignoreCase = true)) {
                reqBuilder.header(k, v)
            }
        }
        if (!task.media.cookie.isNullOrBlank()) {
            reqBuilder.header("Cookie", task.media.cookie)
        }

        client.newCall(reqBuilder.build()).execute().use { res ->
            if (!res.isSuccessful) throw IllegalStateException("HTTPエラー: ${res.code}")
            val ct = res.header("Content-Type")?.lowercase().orEmpty()
            if (ct.startsWith("text/html") || ct.startsWith("application/json")) {
                throw IllegalStateException("動画ではなくWebページ($ct)が返されました")
            }

            val body = res.body ?: throw IllegalStateException("空のレスポンスです")
            val total = body.contentLength()
            var downloaded = 0L
            var lastPercent = -1

            body.byteStream().use { input ->
                FileOutputStream(dest).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (serviceScope.isActive) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (total > 0) {
                            val percent = ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                val msg = "${percent}% (${FileManagerHelper.formatSize(downloaded)} / ${FileManagerHelper.formatSize(total)})"
                                DownloadStateHolder.updateTask(task.id) {
                                    it.copy(progress = percent, message = msg)
                                }
                                updateNotification("${task.fileName} ($percent%)", percent, false)
                            }
                        } else {
                            val msg = "${FileManagerHelper.formatSize(downloaded)} 取得中..."
                            DownloadStateHolder.updateTask(task.id) {
                                it.copy(message = msg)
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * HLSストリームをダウンロードし、fMP4形式だった場合は true を返す
     */
    private suspend fun downloadHls(task: DownloadTask, dest: File): Boolean {
        DownloadStateHolder.updateTask(task.id) {
            it.copy(message = "HLSプレイリスト解析中...")
        }
        val playlist = HlsHelper.resolvePlaylist(
            task.media.url,
            task.media.headers,
            task.media.cookie,
            client
        )

        FileOutputStream(dest).use { output ->
            // fMP4 HLS の初期化セグメント(#EXT-X-MAP)を先頭に書き込む
            if (!playlist.initSegmentUrl.isNullOrBlank()) {
                val initBytes = fetchSegmentWithRetry(playlist.initSegmentUrl, task.media.headers, task.media.cookie)
                output.write(initBytes)
            }

            val segments = playlist.segmentUrls
            segments.forEachIndexed { index, segUrl ->
                if (!serviceScope.isActive) throw CancellationException()
                val bytes = fetchSegmentWithRetry(segUrl, task.media.headers, task.media.cookie)
                output.write(bytes)

                val percent = (((index + 1) * 100) / segments.size).coerceIn(0, 100)
                val msg = "HLS取得中: ${index + 1}/${segments.size} ($percent%)"
                DownloadStateHolder.updateTask(task.id) {
                    it.copy(progress = percent, message = msg)
                }
                updateNotification("${task.fileName} ($percent%)", percent, false)
            }
        }
        return playlist.isFmp4
    }

    private suspend fun fetchSegmentWithRetry(
        segUrl: String,
        headers: Map<String, String>,
        cookie: String?,
        maxRetries: Int = 2
    ): ByteArray {
        var lastError: Exception? = null
        for (attempt in 0..maxRetries) {
            if (!serviceScope.isActive) throw CancellationException()
            try {
                val reqBuilder = Request.Builder().url(segUrl)
                headers.forEach { (k, v) ->
                    if (!k.equals("Range", ignoreCase = true)) {
                        reqBuilder.header(k, v)
                    }
                }
                if (!cookie.isNullOrBlank()) {
                    reqBuilder.header("Cookie", cookie)
                }
                client.newCall(reqBuilder.build()).execute().use { res ->
                    if (!res.isSuccessful) throw IllegalStateException("HTTP ${res.code}")
                    return res.body?.bytes() ?: ByteArray(0)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (attempt < maxRetries) {
                    delay(600L * (attempt + 1))
                }
            }
        }
        throw lastError ?: IllegalStateException("HLSセグメント取得に失敗しました")
    }

    private fun promoteToForeground(text: String, progress: Int, indeterminate: Boolean) {
        val notification = buildNotification(text, progress, indeterminate)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, notification, type)
    }

    private fun updateNotification(text: String, progress: Int, indeterminate: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text, progress, indeterminate))
    }

    private fun buildNotification(text: String, progress: Int, indeterminate: Boolean) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("ニバリス")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, progress, indeterminate)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .build()

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "ダウンロード進捗",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun checkStopSelf() {
        if (activeJobs.isEmpty()) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }
}
