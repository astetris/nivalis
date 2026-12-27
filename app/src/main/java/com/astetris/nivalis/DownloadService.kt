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
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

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
                    YtdlpEngine.cancel(taskId)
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
            val workDir = File(cacheDir, "ytdlp_${task.id}")
            try {
                if (workDir.exists()) workDir.deleteRecursively()
                workDir.mkdirs()

                DownloadStateHolder.updateTask(task.id) {
                    it.copy(status = DownloadStatus.DOWNLOADING, progress = 0, message = "エンジン準備・URL解析中...")
                }
                updateNotification("解析中: ${task.fileName}", 0, true)

                val safeBaseName = FileManagerHelper.sanitizeFileName(task.fileName)
                val request = YtdlpEngine.buildRequest(
                    url = task.media.url,
                    workDir = workDir,
                    safeBaseName = safeBaseName,
                    outputFormat = task.outputFormat
                )

                var lastPct = -1
                YtdlpEngine.executeDownload(applicationContext, task.id, request) { pct, msg ->
                    val isConverting = msg.contains("FFmpeg")
                    DownloadStateHolder.updateTask(task.id) { cur ->
                        cur.copy(
                            status = if (isConverting) DownloadStatus.CONVERTING else DownloadStatus.DOWNLOADING,
                            progress = if (pct in 0..100) pct else cur.progress,
                            message = msg
                        )
                    }
                    if (pct in 0..100 && pct != lastPct) {
                        lastPct = pct
                        updateNotification("${task.fileName} ($pct%)", pct, false)
                    } else if (isConverting) {
                        updateNotification("変換中: ${task.fileName}", 100, true)
                    }
                }

                // 生成された最終ファイルを取得（.part / .ytdl / .temp を除外）
                val generated = workDir.listFiles()
                    ?.filter { f ->
                        f.isFile &&
                            f.length() > 0L &&
                            !f.name.endsWith(".part") &&
                            !f.name.endsWith(".ytdl") &&
                            !f.name.endsWith(".temp")
                    }
                    ?.maxByOrNull { it.length() }
                    ?: throw IllegalStateException("動画・音声ファイルが生成されませんでした")

                val ext = generated.extension.ifBlank {
                    when (task.outputFormat) {
                        OutputFormat.MP3_AUDIO -> "mp3"
                        OutputFormat.M4A_AUDIO -> "m4a"
                        OutputFormat.ORIGINAL -> "mp4"
                    }
                }
                val finalFile = FileManagerHelper.uniqueFile(task.targetDir, safeBaseName, ext)
                generated.copyTo(finalFile, overwrite = true)

                DownloadStateHolder.updateTask(task.id) {
                    it.copy(status = DownloadStatus.CONVERTING, progress = 100, message = "端末フォルダへ保存中...")
                }
                val exported = FileManagerHelper.exportToMediaStore(applicationContext, finalFile)
                val folderHint = when {
                    !exported -> "（アプリ内に保存）"
                    ext.lowercase() in setOf("mp3", "m4a", "aac", "ogg", "wav") -> "（Music/Nivalis に保存済）"
                    else -> "（Movies/Nivalis に保存済）"
                }

                DownloadStateHolder.updateTask(task.id) {
                    it.copy(
                        status = DownloadStatus.COMPLETED,
                        progress = 100,
                        message = "完了: ${finalFile.name} $folderHint",
                        outputFilePath = finalFile.absolutePath
                    )
                }
            } catch (e: YoutubeDL.CanceledException) {
                DownloadStateHolder.updateTask(task.id) {
                    it.copy(status = DownloadStatus.CANCELED, message = "中止しました")
                }
            } catch (e: CancellationException) {
                DownloadStateHolder.updateTask(task.id) {
                    it.copy(status = DownloadStatus.CANCELED, message = "中止しました")
                }
            } catch (e: Exception) {
                val rawMsg = e.message?.lines()?.lastOrNull { it.isNotBlank() } ?: "ダウンロードに失敗しました"
                DownloadStateHolder.updateTask(task.id) {
                    it.copy(
                        status = DownloadStatus.FAILED,
                        message = rawMsg.take(140)
                    )
                }
            } finally {
                workDir.deleteRecursively()
                activeJobs.remove(task.id)
                checkStopSelf()
            }
        }
        activeJobs[task.id] = job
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
