package com.example.download

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Zero-overhead native Android MediaExtractor + MediaMuxer engine.
 * Losslessly combines separate DASH video (MP4/H.264/HEVC or WebM/VP9) and audio (M4A/AAC or Opus)
 * streams into a single playable file without bundling a ~30 MB FFmpeg native binary.
 */
object NativeMediaMuxer {

    private const val BUFFER_CAPACITY_BYTES = 2 * 1024 * 1024 // 2 MB handles 4K keyframes safely

    fun hasAudioTrack(mediaFile: File): Boolean {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(mediaFile.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/", ignoreCase = true)) {
                    return true
                }
            }
            false
        } catch (_: Exception) {
            false
        } finally {
            runCatching { extractor.release() }
        }
    }

    /**
     * Muxes [videoFile] + [audioFile] into a single output file inside [outputDir].
     * Automatically selects MP4 or WebM container based on stream codecs.
     * Returns the produced merged [File].
     */
    fun mux(videoFile: File, audioFile: File, outputDir: File): File {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null

        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            val videoTrackIdx = findTrackIndex(videoExtractor, "video/")
                ?: throw IOException("No video track found in downloaded video stream")
            videoExtractor.selectTrack(videoTrackIdx)
            val videoFormat = videoExtractor.getTrackFormat(videoTrackIdx)
            val videoMime = videoFormat.getString(MediaFormat.KEY_MIME).orEmpty().lowercase()

            audioExtractor.setDataSource(audioFile.absolutePath)
            val audioTrackIdx = findTrackIndex(audioExtractor, "audio/")
                ?: throw IOException("No audio track found in downloaded audio stream")
            audioExtractor.selectTrack(audioTrackIdx)
            val audioFormat = audioExtractor.getTrackFormat(audioTrackIdx)
            val audioMime = audioFormat.getString(MediaFormat.KEY_MIME).orEmpty().lowercase()

            val useWebm = videoMime.contains("vp8") || videoMime.contains("vp9") ||
                audioMime.contains("opus") || audioMime.contains("vorbis")
            val containerFormat = if (useWebm) {
                MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
            } else {
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            }
            val outputExt = if (useWebm) "webm" else "mp4"
            val outputFile = File(outputDir, "merged_output.$outputExt")
            if (outputFile.exists()) outputFile.delete()

            muxer = MediaMuxer(outputFile.absolutePath, containerFormat)

            if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                val rotation = runCatching { videoFormat.getInteger(MediaFormat.KEY_ROTATION) }.getOrDefault(0)
                if (rotation in setOf(0, 90, 180, 270)) {
                    muxer.setOrientationHint(rotation)
                }
            }

            val muxVideoTrack = muxer.addTrack(videoFormat)
            val muxAudioTrack = muxer.addTrack(audioFormat)
            muxer.start()

            val buffer = ByteBuffer.allocate(BUFFER_CAPACITY_BYTES)
            val bufferInfo = MediaCodec.BufferInfo()

            copySamples(videoExtractor, muxer, muxVideoTrack, buffer, bufferInfo)
            copySamples(audioExtractor, muxer, muxAudioTrack, buffer, bufferInfo)

            muxer.stop()
            return outputFile
        } finally {
            runCatching { muxer?.release() }
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor.release() }
        }
    }

    private fun findTrackIndex(extractor: MediaExtractor, mimePrefix: String): Int? {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith(mimePrefix, ignoreCase = true)) {
                return i
            }
        }
        return null
    }

    private fun copySamples(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        muxTrackIndex: Int,
        buffer: ByteBuffer,
        bufferInfo: MediaCodec.BufferInfo
    ) {
        var lastPtsUs = -1L
        while (true) {
            buffer.clear()
            val sampleSize = extractor.readSampleData(buffer, 0)
            if (sampleSize < 0) break

            val rawPts = extractor.sampleTime
            val safePts = when {
                rawPts < 0L -> if (lastPtsUs >= 0L) lastPtsUs + 1L else 0L
                lastPtsUs >= 0L && rawPts < lastPtsUs -> lastPtsUs
                else -> rawPts
            }
            lastPtsUs = safePts

            val sampleFlags = extractor.sampleFlags
            var codecFlags = 0
            if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
            }

            bufferInfo.offset = 0
            bufferInfo.size = sampleSize
            bufferInfo.presentationTimeUs = safePts
            bufferInfo.flags = codecFlags

            muxer.writeSampleData(muxTrackIndex, buffer, bufferInfo)
            extractor.advance()
        }
    }
}
