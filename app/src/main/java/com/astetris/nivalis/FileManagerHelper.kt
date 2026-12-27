package com.astetris.nivalis

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File

object FileManagerHelper {

    fun getRootDir(context: Context): File {
        val dir = File(context.getExternalFilesDir(null), "Nivalis")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun sanitizeFileName(raw: String): String {
        val cleaned = raw.replace(Regex("""[\\/:*?"<>|]"""), "_").trim()
        val trimmed = if (cleaned.length > 70) cleaned.substring(0, 70) else cleaned
        return if (trimmed.isBlank()) "nivalis_${System.currentTimeMillis()}" else trimmed
    }

    fun uniqueFile(dir: File, baseName: String, ext: String): File {
        if (!dir.exists()) dir.mkdirs()
        val safeExt = ext.trimStart('.')
        var candidate = File(dir, "$baseName.$safeExt")
        var idx = 1
        while (candidate.exists()) {
            candidate = File(dir, "${baseName}($idx).$safeExt")
            idx++
        }
        return candidate
    }

    fun getMimeType(file: File): String {
        return when (file.extension.lowercase()) {
            "mp4" -> "video/mp4"
            "webm" -> "video/webm"
            "ts" -> "video/mp2t"
            "m4a" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            "aac" -> "audio/aac"
            "ogg" -> "audio/ogg"
            "wav" -> "audio/wav"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase())
                ?: "application/octet-stream"
        }
    }

    fun formatSize(bytes: Long): String {
        return when {
            bytes >= 1024L * 1024L * 1024L -> String.format("%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format("%.1f KB", bytes / 1024.0)
            else -> "$bytes B"
        }
    }

    fun openWithExternalPlayer(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, getMimeType(file))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "プレイヤーで再生"))
    }

    fun shareFile(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = getMimeType(file)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "ファイルを共有"))
    }

    fun exportToMediaStore(context: Context, file: File): Boolean {
        if (!file.exists() || file.length() <= 0L) return false
        val mime = getMimeType(file)
        val isAudio = mime.startsWith("audio/")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val primaryCollection = if (isAudio) {
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            } else {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            }
            val primaryPath = if (isAudio) {
                "${Environment.DIRECTORY_MUSIC}/Nivalis"
            } else {
                "${Environment.DIRECTORY_MOVIES}/Nivalis"
            }

            if (insertIntoMediaStoreQ(context, file, primaryCollection, primaryPath, mime)) {
                return true
            }
            // .ts 等で Movies/Music が拒否された場合は Download/Nivalis へフォールバック
            return insertIntoMediaStoreQ(
                context,
                file,
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                "${Environment.DIRECTORY_DOWNLOADS}/Nivalis",
                mime
            )
        }

        return try {
            val pubDir = File(
                Environment.getExternalStoragePublicDirectory(
                    if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
                ),
                "Nivalis"
            )
            if (!pubDir.exists()) pubDir.mkdirs()
            val dest = File(pubDir, file.name)
            file.copyTo(dest, overwrite = true)
            MediaScannerConnection.scanFile(context, arrayOf(dest.absolutePath), arrayOf(mime), null)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun insertIntoMediaStoreQ(
        context: Context,
        file: File,
        collection: android.net.Uri,
        relativePath: String,
        mime: String
    ): Boolean {
        return try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(collection, values) ?: return false
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { input -> input.copyTo(out) }
                } ?: run {
                    resolver.delete(uri, null, null)
                    return false
                }
                val done = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                resolver.update(uri, done, null, null)
                true
            } catch (_: Exception) {
                resolver.delete(uri, null, null)
                false
            }
        } catch (_: Exception) {
            false
        }
    }
}
