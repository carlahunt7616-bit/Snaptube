package com.example.analyzer

import android.content.Context
import android.util.Log
import com.example.data.model.AnalyzedMedia
import com.example.data.model.MediaFormat
import com.example.data.model.MediaOption
import com.example.data.model.MediaType
import com.example.data.model.PlatformType
import com.yausername.ffmpeg.FFmpeg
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
 * Manages thread-safe lazy initialization of bundled yt-dlp + FFmpeg native engines
 * and parses VideoInfo streams into clean, playable Music & Video download options.
 */
class YtDlpManager(private val context: Context) {

    private val initMutex = Mutex()
    @Volatile
    private var ytDlpReady = false
    @Volatile
    private var ffmpegReady = false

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

            val ffOk = runCatching {
                FFmpeg.getInstance().init(appCtx)
                true
            }.onFailure { err ->
                Log.w(TAG, "FFmpeg init failed (single-stream downloads still work)", err)
            }.getOrDefault(false)

            ytDlpReady = dlOk
            ffmpegReady = ffOk
            dlOk
        }
    }

    fun isFfmpegReady(): Boolean = ffmpegReady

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
        val bestAudioFormat = pickBestAudioFormat(formats)
        val bestAudioBytes = estimateFormatBytes(bestAudioFormat, durationSec)

        val options = mutableListOf<MediaOption>()

        // 1. MUSIC (AUDIO) OPTIONS
        val m4aSize = when {
            bestAudioBytes > 0L -> bestAudioBytes
            durationSec > 0L -> (durationSec * 128_000L) / 8L
            else -> -1L
        }
        val m4aFormatSelector = bestAudioFormat?.formatId?.let { "$it/bestaudio[ext=m4a]/bestaudio/best" }
            ?: "bestaudio[ext=m4a]/bestaudio/best"

        options.add(
            MediaOption(
                id = "ytdlp_audio_m4a_128",
                mediaType = MediaType.AUDIO,
                format = MediaFormat.M4A,
                qualityLabel = "128K M4A",
                downloadUrl = sourceUrl,
                estimatedBytes = m4aSize,
                supportsRange = true,
                isExtraFormat = false,
                extractorFormatId = m4aFormatSelector,
                audioBitrateKbps = 128
            )
        )

        val mp3_128Size = if (durationSec > 0L) (durationSec * 128_000L) / 8L else m4aSize
        options.add(
            MediaOption(
                id = "ytdlp_audio_mp3_128",
                mediaType = MediaType.AUDIO,
                format = MediaFormat.MP3,
                qualityLabel = "Classic 128K MP3",
                downloadUrl = sourceUrl,
                estimatedBytes = mp3_128Size,
                supportsRange = true,
                isExtraFormat = false,
                extractorFormatId = "bestaudio/best",
                audioBitrateKbps = 128
            )
        )

        val mp3_192Size = if (durationSec > 0L) (durationSec * 192_000L) / 8L else -1L
        options.add(
            MediaOption(
                id = "ytdlp_audio_mp3_192",
                mediaType = MediaType.AUDIO,
                format = MediaFormat.MP3,
                qualityLabel = "High 192K MP3",
                downloadUrl = sourceUrl,
                estimatedBytes = mp3_192Size,
                supportsRange = true,
                isExtraFormat = true,
                extractorFormatId = "bestaudio/best",
                audioBitrateKbps = 192
            )
        )

        val mp3_320Size = if (durationSec > 0L) (durationSec * 320_000L) / 8L else -1L
        options.add(
            MediaOption(
                id = "ytdlp_audio_mp3_320",
                mediaType = MediaType.AUDIO,
                format = MediaFormat.MP3,
                qualityLabel = "Studio 320K MP3",
                downloadUrl = sourceUrl,
                estimatedBytes = mp3_320Size,
                supportsRange = true,
                isExtraFormat = true,
                extractorFormatId = "bestaudio/best",
                audioBitrateKbps = 320
            )
        )

        // 2. VIDEO OPTIONS GROUPED BY RESOLUTION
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

            val selector = when {
                chosenId != null && hasAudio -> "$chosenId/best[height<=$height]/best"
                chosenId != null && bestAudioFormat?.formatId != null ->
                    "$chosenId+${bestAudioFormat.formatId}/bestvideo[height<=$height][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=$height]+bestaudio/best[height<=$height]/best"
                chosenId != null ->
                    "$chosenId+bestaudio/bestvideo[height<=$height]+bestaudio/best[height<=$height]/best"
                else ->
                    "bestvideo[height<=$height][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=$height]+bestaudio/best[height<=$height]/best"
            }

            val videoBytes = estimateFormatBytes(chosen, durationSec)
            val combinedBytes = when {
                videoBytes > 0L && hasAudio -> videoBytes
                videoBytes > 0L && bestAudioBytes > 0L -> videoBytes + bestAudioBytes
                videoBytes > 0L -> videoBytes
                else -> -1L
            }

            val label = heightToQualityLabel(height)
            val isPopular = height in setOf(360, 480, 720, 1080)

            videoOptions.add(
                MediaOption(
                    id = "ytdlp_video_${height}p",
                    mediaType = MediaType.VIDEO,
                    format = MediaFormat.MP4,
                    qualityLabel = label,
                    downloadUrl = sourceUrl,
                    estimatedBytes = combinedBytes,
                    supportsRange = true,
                    isExtraFormat = !isPopular,
                    extractorFormatId = selector
                )
            )
        }

        // If a platform (e.g., TikTok/Reels/Shorts/FB) has formats without height buckets, add Best Quality MP4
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
                    extractorFormatId = "bestvideo[ext=mp4]+bestaudio[ext=m4a]/best[ext=mp4]/bestvideo+bestaudio/best"
                )
            )
        } else if (videoOptions.none { !it.isExtraFormat }) {
            // Ensure at least the top 2 available resolutions are visible immediately
            val promoted = videoOptions.takeLast(2).map { it.copy(isExtraFormat = false) }
            val promotedIds = promoted.map { it.id }.toSet()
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

    private fun pickBestAudioFormat(formats: List<VideoFormat>): VideoFormat? {
        val audioOnly = formats.filter { fmt ->
            val vcodec = fmt.vcodec?.lowercase().orEmpty()
            val acodec = fmt.acodec?.lowercase().orEmpty()
            (vcodec.isBlank() || vcodec == "none") && acodec.isNotBlank() && acodec != "none"
        }
        if (audioOnly.isEmpty()) return null
        return audioOnly.sortedWith(
            compareByDescending<VideoFormat> { it.ext.equals("m4a", ignoreCase = true) }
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
    }
}
