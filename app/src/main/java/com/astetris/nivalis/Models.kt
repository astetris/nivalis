package com.astetris.nivalis

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.UUID

enum class MediaType(val label: String) {
    PAGE_YTDLP("ページ自動解析 (yt-dlp)"),
    MP4("動画 (MP4/WebM)"),
    HLS_M3U8("HLSストリーム (.m3u8)"),
    AUDIO("音声ファイル")
}

enum class OutputFormat(val label: String) {
    ORIGINAL("MP4動画"),
    M4A_AUDIO("M4A音声"),
    MP3_AUDIO("MP3音声")
}

enum class DownloadStatus {
    QUEUED,
    DOWNLOADING,
    CONVERTING,
    COMPLETED,
    FAILED,
    CANCELED
}

data class DetectedMedia(
    val url: String,
    val type: MediaType,
    val titleHint: String,
    val headers: Map<String, String>,
    val cookie: String?,
    val mimeType: String = "",
    val durationSec: Int = -1
)

data class DownloadTask(
    val id: String = UUID.randomUUID().toString(),
    val media: DetectedMedia,
    val outputFormat: OutputFormat,
    val fileName: String,
    val targetDir: File,
    val progress: Int = 0,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val message: String = "待機中...",
    val outputFilePath: String? = null
)

object DownloadStateHolder {
    private val _detectedMedia = MutableStateFlow<List<DetectedMedia>>(emptyList())
    val detectedMedia: StateFlow<List<DetectedMedia>> = _detectedMedia.asStateFlow()

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    fun clearDetectedMedia() {
        _detectedMedia.value = emptyList()
    }

    fun addDetectedMedia(item: DetectedMedia) {
        _detectedMedia.update { current ->
            val existingIdx = current.indexOfFirst { it.url == item.url }
            if (existingIdx >= 0) {
                val old = current[existingIdx]
                val merged = old.copy(
                    mimeType = old.mimeType.ifBlank { item.mimeType },
                    durationSec = if (old.durationSec > 0) old.durationSec else item.durationSec,
                    titleHint = if (old.titleHint == "nivalis_media" && item.titleHint.isNotBlank()) item.titleHint else old.titleHint
                )
                current.toMutableList().apply { this[existingIdx] = merged }
            } else {
                listOf(item) + current
            }
        }
    }

    fun addTask(task: DownloadTask) {
        _tasks.update { current -> listOf(task) + current }
    }

    fun getTask(id: String): DownloadTask? {
        return _tasks.value.firstOrNull { it.id == id }
    }

    fun updateTask(id: String, transform: (DownloadTask) -> DownloadTask) {
        _tasks.update { list ->
            list.map { if (it.id == id) transform(it) else it }
        }
    }

    fun removeTask(id: String) {
        _tasks.update { list -> list.filterNot { it.id == id } }
    }
}
