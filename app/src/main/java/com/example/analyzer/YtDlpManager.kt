package com.example.analyzer

import android.content.Context
import android.util.Log
import com.example.data.model.AnalyzedMedia
import com.example.data.model.MediaFormat
import com.example.data.model.MediaOption
import com.example.data.model.MediaType
import com.example.data.model.PlatformType
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.mapper.VideoFormat
import com.yausername.youtubedl_android.mapper.VideoInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Manages thread-safe lazy initialization of bundled yt-dlp native engine
 * and maps VideoInfo streams into clean, playable Music & Video download options.
 * Uses Android's built-in MediaMuxer for zero-overhead HD video + audio merging.
 */
class YtDlpManager(private val context: Context) {

    private val initMutex = Mutex()
    @Volatile
    private var ytDlpReady = false

    suspend fun ensureInitialized(): Boolean = withContext(Dispatchers.IO) {
        if (ytDlpReady) return@withContext true
        initMutex.withLock {
            if (ytDlpReady) return@withLock true
            val appCtx = context.applicationContext
            val dlOk = runCatching {
                YoutubeDL.getInstance().init(appCtx)
                true
            }.onFailure { err ->
                Log.e(TAG, "YoutubeDL init failed", err)
            }.getOrDefault(false)

            ytDlpReady = dlOk
            dlOk
        }
    }

    suspend fun extractMedia(
        url: String,
        detectedPlatform: PlatformType
    ): Result<AnalyzedMedia> = withContext(Dispatchers.IO) {
        if (!ensureInitialized()) {
            return@withContext Result.failure(
                IllegalStateException("Media extractor engine could not initialize on this device.")
            )
        }

        runCatching {
            val request = YoutubeDLRequest(url).apply {
                addOption("--no-playlist")
                addOption("--no-warnings")
                addOption("--socket-timeout", "15")
            }
            val info = YoutubeDL.getInstance().getInfo(request)
            mapVideoInfoToAnalyzedMedia(url, detectedPlatform, info)
        }
    }

    private fun mapVideoInfoToAnalyzedMedia(
        sourceUrl: String,
        platform: PlatformType,
        info: VideoInfo
    ): AnalyzedMedia {
        val title = info.title?.trim()?.takeIf { it.isNotBlank() } ?: "${platform.displayName} Video"
        val thumbnail = info.thumbnail?.takeIf { it.isNotBlank() }
        val durationSec = info.duration.toLong().coerceAtLeast(0L)
        val durationLabel = formatDuration(durationSec)

        val formats = info.formats.orEmpty()
        val audioFormats = formats.filter { fmt ->
            val vcodec = fmt.vcodec?.lowercase().orEmpty()
            val acodec = fmt.acodec?.lowercase().orEmpty()
            (vcodec.isBlank() || vcodec == "none") && acodec.isNotBlank() && acodec != "none"
        }

        val bestM4aAudio = pickBestAudioFormat(audioFormats, preferM4a = true)
        val bestAnyAudio = bestM4aAudio ?: pickBestAudioFormat(audioFormats, preferM4a = false)
        val bestAudioBytes = estimateFormatBytes(bestAnyAudio, durationSec)

        val options = mutableListOf<MediaOption>()

        // 1. MUSIC (NATIVE AUDIO STREAMS — ZERO TRANSCODING DELAY, PLAYABLE EVERYWHERE)
        val bestAudioExt = bestAnyAudio?.ext?.lowercase().orEmpty()
        val primaryAudioFormat = when (bestAudioExt) {
            "mp3" -> MediaFormat.MP3
            "ogg", "opus" -> MediaFormat.OGG
            else -> MediaFormat.M4A
        }
        val primaryAudioKbps = bestAnyAudio?.tbr?.toDouble()?.toInt()?.takeIf { it > 0 } ?: 128
        val primaryAudioSelector = bestAnyAudio?.formatId?.let {
            "$it/bestaudio[ext=m4a]/bestaudio/best"
        } ?: "bestaudio[ext=m4a]/bestaudio/best"

        options.add(
            MediaOption(
                id = "ytdlp_audio_hq",
                mediaType = MediaType.AUDIO,
                format = primaryAudioFormat,
                qualityLabel = "${primaryAudioKbps}K ${primaryAudioFormat.ext.uppercase()} (HD)",
                downloadUrl = sourceUrl,
                estimatedBytes = if (bestAudioBytes > 0L) bestAudioBytes else (durationSec * primaryAudioKbps * 1000L / 8L).takeIf { durationSec > 0L } ?: -1L,
                supportsRange = true,
                isExtraFormat = false,
                extractorFormatId = primaryAudioSelector,
                audioBitrateKbps = primaryAudioKbps
            )
        )

        // Offer compact / data-saver audio option if a lower-bitrate M4A/audio stream exists
        val lowerAudio = audioFormats
            .filter { it.formatId != bestAnyAudio?.formatId && it.ext.equals("m4a", ignoreCase = true) }
            .minByOrNull { it.tbr.toDouble().takeIf { b -> b > 0.0 } ?: 999.0 }
            ?: audioFormats
                .filter { it.formatId != bestAnyAudio?.formatId }
                .minByOrNull { it.tbr.toDouble().takeIf { b -> b > 0.0 } ?: 999.0 }

        if (lowerAudio != null && !lowerAudio.formatId.isNullOrBlank()) {
            val lowExt = lowerAudio.ext?.lowercase().orEmpty()
            val lowFormat = when (lowExt) {
                "mp3" -> MediaFormat.MP3
                "webm", "ogg", "opus" -> MediaFormat.OGG
                else -> MediaFormat.M4A
            }
            val lowKbps = lowerAudio.tbr.toDouble().toInt().takeIf { it > 0 } ?: 64
            options.add(
                MediaOption(
                    id = "ytdlp_audio_saver",
                    mediaType = MediaType.AUDIO,
                    format = lowFormat,
                    qualityLabel = "${lowKbps}K ${lowFormat.ext.uppercase()} (Saver)",
                    downloadUrl = sourceUrl,
                    estimatedBytes = estimateFormatBytes(lowerAudio, durationSec),
                    supportsRange = true,
                    isExtraFormat = false,
                    extractorFormatId = "${lowerAudio.formatId}/worstaudio[ext=m4a]/bestaudio/best",
                    audioBitrateKbps = lowKbps
                )
            )
        }

        // 2. VIDEO OPTIONS GROUPED BY RESOLUTION (SINGLE-STREAM OR NATIVE MEDIAMUXER MERGE)
        val videoFormats = formats.filter { fmt ->
            val vcodec = fmt.vcodec?.lowercase().orEmpty()
            val hasVideo = (vcodec.isNotBlank() && vcodec != "none") || fmt.height > 0
            val ext = fmt.ext?.lowercase().orEmpty()
            hasVideo && ext != "mhtml" && ext != "jpg" && ext != "webp"
        }

        val groupedByBucket = linkedMapOf<Int, MutableList<VideoFormat>>()
        for (fmt in videoFormats) {
            val bucket = normalizeHeightBucket(fmt.height)
            if (bucket > 0) {
                groupedByBucket.getOrPut(bucket) { mutableListOf() }.add(fmt)
            }
        }

        val videoOptions = mutableListOf<MediaOption>()
        val sortedHeights = groupedByBucket.keys.sorted()

        for (height in sortedHeights) {
            val candidates = groupedByBucket[height].orEmpty()
            val chosen = pickBestVideoForHeight(candidates) ?: continue
            val hasAudio = !chosen.acodec.isNullOrBlank() && !chosen.acodec.equals("none", ignoreCase = true)
            val chosenId = chosen.formatId?.takeIf { it.isNotBlank() }

            val chosenIsWebm = chosen.ext.equals("webm", ignoreCase = true) ||
                chosen.vcodec?.lowercase().orEmpty().let { it.contains("vp9") || it.contains("vp8") }

            val matchingAudio = if (chosenIsWebm) {
                pickBestAudioFormat(audioFormats, preferM4a = false)
            } else {
                bestM4aAudio ?: bestAnyAudio
            }
            val matchingAudioBytes = estimateFormatBytes(matchingAudio, durationSec)

            val selector = if (hasAudio) {
                // Progressive/muxed stream (already has audio — 1-pass direct yt-dlp download)
                if (chosenId != null) "$chosenId/best[height<=$height][ext=mp4]/best[height<=$height]/best"
                else "best[height<=$height][ext=mp4]/best[height<=$height]/best"
            } else {
                // Video-only DASH stream — download video & audio separately and merge natively via Android MediaMuxer
                val videoSel = if (chosenId != null) {
                    "$chosenId/bestvideo[height<=$height][ext=mp4]/bestvideo[height<=$height]"
                } else {
                    "bestvideo[height<=$height][ext=mp4]/bestvideo[height<=$height]"
                }
                val audioSel = if (matchingAudio?.formatId != null) {
                    "${matchingAudio.formatId}/bestaudio[ext=m4a]/bestaudio"
                } else {
                    "bestaudio[ext=m4a]/bestaudio"
                }
                "$MUX_PREFIX$videoSel$MUX_SEPARATOR$audioSel"
            }

            val videoBytes = estimateFormatBytes(chosen, durationSec)
            val combinedBytes = when {
                videoBytes > 0L && hasAudio -> videoBytes
                videoBytes > 0L && matchingAudioBytes > 0L -> videoBytes + matchingAudioBytes
                videoBytes > 0L -> videoBytes
                else -> -1L
            }

            val outFormat = if (chosenIsWebm && !hasAudio) MediaFormat.WEBM else MediaFormat.MP4
            val label = heightToQualityLabel(height)
            val isPopular = height in setOf(360, 480, 720, 1080)

            videoOptions.add(
                MediaOption(
                    id = "ytdlp_video_${height}p",
                    mediaType = MediaType.VIDEO,
                    format = outFormat,
                    qualityLabel = label,
                    downloadUrl = sourceUrl,
                    estimatedBytes = combinedBytes,
                    supportsRange = true,
                    isExtraFormat = !isPopular,
                    extractorFormatId = selector
                )
            )
        }

        // Fallback for platforms (TikTok, Reels, FB, Pinterest, X) without height buckets
        if (videoOptions.isEmpty()) {
            val fallbackSize = when {
                info.fileSize > 0L -> info.fileSize
                info.fileSizeApproximate > 0L -> info.fileSizeApproximate
                else -> estimateFormatBytes(videoFormats.lastOrNull(), durationSec)
            }
            videoOptions.add(
                MediaOption(
                    id = "ytdlp_video_best",
                    mediaType = MediaType.VIDEO,
                    format = MediaFormat.MP4,
                    qualityLabel = "Best Quality HD",
                    downloadUrl = sourceUrl,
                    estimatedBytes = fallbackSize,
                    supportsRange = true,
                    isExtraFormat = false,
                    extractorFormatId = "best[ext=mp4]/best"
                )
            )
        } else if (videoOptions.none { !it.isExtraFormat }) {
            val promotedIds = videoOptions.takeLast(2).map { it.id }.toSet()
            val updated = videoOptions.map { opt ->
                if (opt.id in promotedIds) opt.copy(isExtraFormat = false) else opt
            }
            videoOptions.clear()
            videoOptions.addAll(updated)
        }

        options.addAll(videoOptions)

        val primarySize = videoOptions
            .firstOrNull { !it.isExtraFormat && it.estimatedBytes > 0L }?.estimatedBytes
            ?: info.fileSize.takeIf { it > 0L }
            ?: info.fileSizeApproximate.takeIf { it > 0L }
            ?: -1L

        return AnalyzedMedia(
            sourceUrl = sourceUrl,
            platform = platform,
            title = title,
            thumbnailUrl = thumbnail,
            durationLabel = durationLabel,
            primarySizeBytes = primarySize,
            options = options,
            isSupportedForDownload = true,
            unsupportedReason = null
        )
    }

    private fun pickBestAudioFormat(formats: List<VideoFormat>, preferM4a: Boolean): VideoFormat? {
        if (formats.isEmpty()) return null
        return formats.sortedWith(
            compareByDescending<VideoFormat> {
                if (preferM4a) {
                    it.ext.equals("m4a", ignoreCase = true) ||
                        it.acodec?.lowercase().orEmpty().startsWith("mp4a")
                } else {
                    it.ext.equals("webm", ignoreCase = true) ||
                        it.acodec?.lowercase().orEmpty().contains("opus")
                }
            }
                .thenByDescending { it.tbr.toDouble() }
                .thenByDescending { maxOf(it.fileSize, it.fileSizeApproximate) }
        ).firstOrNull()
    }

    private fun pickBestVideoForHeight(candidates: List<VideoFormat>): VideoFormat? {
        return candidates.sortedWith(
            compareByDescending<VideoFormat> {
                val vc = it.vcodec?.lowercase().orEmpty()
                vc.startsWith("avc1") || vc.startsWith("h264")
            }
                .thenByDescending { it.ext.equals("mp4", ignoreCase = true) }
                .thenByDescending { !it.acodec.isNullOrBlank() && !it.acodec.equals("none", ignoreCase = true) }
                .thenByDescending { it.tbr.toDouble() }
        ).firstOrNull()
    }

    private fun estimateFormatBytes(fmt: VideoFormat?, durationSec: Long): Long {
        if (fmt == null) return -1L
        if (fmt.fileSize > 0L) return fmt.fileSize
        if (fmt.fileSizeApproximate > 0L) return fmt.fileSizeApproximate
        val tbrKbps = fmt.tbr.toDouble()
        if (tbrKbps > 0.0 && durationSec > 0L) {
            return ((tbrKbps * 1000.0 * durationSec) / 8.0).toLong()
        }
        return -1L
    }

    private fun normalizeHeightBucket(height: Int): Int = when {
        height <= 0 -> 0
        height <= 180 -> 144
        height <= 290 -> 240
        height <= 410 -> 360
        height <= 560 -> 480
        height <= 840 -> 720
        height <= 1200 -> 1080
        height <= 1650 -> 1440
        else -> 2160
    }

    private fun heightToQualityLabel(height: Int): String = when (height) {
        144 -> "144p"
        240 -> "240p"
        360 -> "360p"
        480 -> "480p"
        720 -> "720p HD"
        1080 -> "1080p Full HD"
        1440 -> "2K 1440p"
        2160 -> "4K Ultra HD"
        else -> "${height}p"
    }

    private fun formatDuration(totalSeconds: Long): String? {
        if (totalSeconds <= 0L) return null
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%d:%02d", minutes, seconds)
        }
    }

    companion object {
        private const val TAG = "YtDlpManager"
        const val MUX_PREFIX = "MUX|"
        const val MUX_SEPARATOR = "||"
    }
}
