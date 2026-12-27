package com.astetris.nivalis

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.os.Build
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

object MediaExtractorHelper {

    /**
     * ファイルがAndroidで実際に映像または音声として読み込めるか検証する
     */
    fun verifyPlayable(file: File): Boolean {
        if (!file.exists() || file.length() < 128L) return false
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
            val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            (hasAudio == "yes" || hasVideo == "yes" || duration > 0L)
        } catch (_: Exception) {
            false
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * HLSのTS結合ファイル等をAndroid標準プレイヤーで再生できるMP4コンテナへ無劣化リマックスする
     */
    fun remuxToMp4(inputFile: File, outputFile: File): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        return try {
            extractor.setDataSource(inputFile.absolutePath)
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val trackMap = mutableMapOf<Int, Int>()
            val lastPtsMap = mutableMapOf<Int, Long>()

            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    try {
                        val dstTrack = muxer.addTrack(format)
                        trackMap[i] = dstTrack
                        lastPtsMap[i] = -1L
                        extractor.selectTrack(i)
                    } catch (_: Exception) {
                        // MP4コンテナ非対応トラックはスキップ
                    }
                }
            }

            if (trackMap.isEmpty()) return false

            muxer.start()
            muxerStarted = true

            val buffer = ByteBuffer.allocate(2 * 1024 * 1024)
            val bufferInfo = MediaCodec.BufferInfo()

            while (true) {
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break

                val srcTrack = extractor.sampleTrackIndex
                val dstTrack = trackMap[srcTrack]
                if (dstTrack != null) {
                    val rawPts = extractor.sampleTime.coerceAtLeast(0L)
                    val prevPts = lastPtsMap[srcTrack] ?: -1L
                    val safePts = if (rawPts <= prevPts) prevPts + 1L else rawPts
                    lastPtsMap[srcTrack] = safePts

                    bufferInfo.offset = 0
                    bufferInfo.size = sampleSize
                    bufferInfo.presentationTimeUs = safePts
                    bufferInfo.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }
                    muxer.writeSampleData(dstTrack, buffer, bufferInfo)
                }
                extractor.advance()
            }

            true
        } catch (_: Exception) {
            outputFile.delete()
            false
        } finally {
            try {
                if (muxerStarted) muxer?.stop()
            } catch (_: Exception) {
                outputFile.delete()
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 動画ファイルから音声トラックを無劣化でM4Aへ抽出する（PTS単調増加を保証）
     */
    fun extractM4aAudio(inputFile: File, outputFile: File): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        return try {
            extractor.setDataSource(inputFile.absolutePath)
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = format
                    break
                }
            }
            if (audioTrackIndex < 0 || audioFormat == null) return false

            extractor.selectTrack(audioTrackIndex)
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val muxerTrackIndex = muxer.addTrack(audioFormat)
            muxer.start()
            muxerStarted = true

            val buffer = ByteBuffer.allocate(1024 * 1024)
            val bufferInfo = MediaCodec.BufferInfo()
            var lastPts = -1L

            while (true) {
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break

                val rawPts = extractor.sampleTime.coerceAtLeast(0L)
                val safePts = if (rawPts <= lastPts) lastPts + 1L else rawPts
                lastPts = safePts

                bufferInfo.offset = 0
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = safePts
                bufferInfo.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                muxer.writeSampleData(muxerTrackIndex, buffer, bufferInfo)
                extractor.advance()
            }
            true
        } catch (_: Exception) {
            outputFile.delete()
            false
        } finally {
            try {
                if (muxerStarted) muxer?.stop()
            } catch (_: Exception) {
                outputFile.delete()
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 動画・音声ファイルをMediaCodecで16-bit PCMへデコードし、jump3r(LAME)で192kbps MP3へ変換する
     */
    fun extractMp3Audio(inputFile: File, outputFile: File, cacheDir: File): Boolean {
        val tempWav = File(cacheDir, "tmp_pcm_${System.currentTimeMillis()}.wav")
        return try {
            val decoded = decodeAudioTo16BitWav(inputFile, tempWav)
            if (!decoded || !tempWav.exists() || tempWav.length() <= 44L) {
                return false
            }

            val main = de.sciss.jump3r.Main()
            main.run(arrayOf("-b", "192", tempWav.absolutePath, outputFile.absolutePath))

            outputFile.exists() && outputFile.length() > 1024L && verifyPlayable(outputFile)
        } catch (_: Exception) {
            outputFile.delete()
            false
        } finally {
            tempWav.delete()
        }
    }

    private fun decodeAudioTo16BitWav(inputFile: File, wavFile: File): Boolean {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            extractor.setDataSource(inputFile.absolutePath)
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = format
                    break
                }
            }
            if (audioTrackIndex < 0 || audioFormat == null) return false

            val mime = audioFormat.getString(MediaFormat.KEY_MIME) ?: return false
            var sampleRate = audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channelCount = audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

            extractor.selectTrack(audioTrackIndex)
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(audioFormat, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var totalPcmBytes = 0L

            BufferedOutputStream(FileOutputStream(wavFile), 64 * 1024).use { out ->
                out.write(ByteArray(44))

                while (!outputDone) {
                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx)
                            if (inBuf != null) {
                                val sampleSize = extractor.readSampleData(inBuf, 0)
                                if (sampleSize < 0) {
                                    codec.queueInputBuffer(
                                        inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                    )
                                    inputDone = true
                                } else {
                                    val pts = extractor.sampleTime.coerceAtLeast(0L)
                                    codec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                                    extractor.advance()
                                }
                            }
                        }
                    }

                    val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val newFmt = codec.outputFormat
                            if (newFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                sampleRate = newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            }
                            if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                channelCount = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                                newFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)
                            ) {
                                pcmEncoding = newFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            }
                        }
                        outIdx >= 0 -> {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null && bufferInfo.size > 0) {
                                val raw = ByteArray(bufferInfo.size)
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                outBuf.get(raw)

                                val pcm16 = convertTo16BitStereoOrMono(raw, pcmEncoding, channelCount)
                                out.write(pcm16)
                                totalPcmBytes += pcm16.size
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputDone = true
                            }
                        }
                    }
                }
                out.flush()
            }

            if (totalPcmBytes <= 0L) return false
            val outChannels = if (channelCount <= 1) 1 else 2
            writeWavHeader(wavFile, totalPcmBytes, sampleRate, outChannels, 16)
            true
        } catch (_: Exception) {
            wavFile.delete()
            false
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            try {
                codec?.release()
            } catch (_: Exception) {
            }
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun convertTo16BitStereoOrMono(raw: ByteArray, pcmEncoding: Int, channels: Int): ByteArray {
        val shorts: ShortArray = if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
            val count = raw.size / 4
            val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            ShortArray(count) {
                val f = bb.float.coerceIn(-1f, 1f)
                (f * 32767f).toInt().toShort()
            }
        } else {
            val count = raw.size / 2
            val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            ShortArray(count) { bb.short }
        }

        // 3ch以上の場合は先頭2ch(L/R)へダウンミックス
        val finalShorts = if (channels > 2) {
            val frames = shorts.size / channels
            val out = ShortArray(frames * 2)
            for (f in 0 until frames) {
                out[f * 2] = shorts[f * channels]
                out[f * 2 + 1] = shorts[f * channels + 1]
            }
            out
        } else {
            shorts
        }

        val outBuf = ByteBuffer.allocate(finalShorts.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in finalShorts) {
            outBuf.putShort(s)
        }
        return outBuf.array()
    }

    private fun writeWavHeader(
        wavFile: File,
        pcmDataSize: Long,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int
    ) {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = (channels * bitsPerSample / 8).toShort()
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)

        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt((pcmDataSize + 36L).toInt())
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1)
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort(blockAlign)
        header.putShort(bitsPerSample.toShort())
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcmDataSize.toInt())

        RandomAccessFile(wavFile, "rw").use { raf ->
            raf.seek(0)
            raf.write(header.array())
        }
    }
}
