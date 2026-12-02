package com.example.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.analyzer.YtDlpManager
import com.example.data.local.DownloadRepository
import com.example.data.local.DownloadTaskEntity
import com.example.data.local.SettingsRepository
import com.example.data.model.AnalyzedMedia
import com.example.data.model.DownloadStatus
import com.example.data.model.FormatUtils
import com.example.data.model.MediaFormat
import com.example.data.model.MediaOption
import com.example.data.model.MediaType
import com.example.notification.NotificationHelper
import com.example.storage.MediaStorageManager
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

sealed class EnqueueResult {
    data class Enqueued(val taskId: Long) : EnqueueResult()
    data object DuplicateActive : EnqueueResult()
    data object WifiRequired : EnqueueResult()
}

class DownloadEngine(
    private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val ytDlpManager: YtDlpManager,
    private val downloadRepository: DownloadRepository,
    private val settingsRepository: SettingsRepository,
    private val storageManager: MediaStorageManager,
    private val notificationHelper: NotificationHelper
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val schedulerMutex = Mutex()
    private val activeJobs = ConcurrentHashMap<Long, Job>()
    private val activeTaskSnapshots = ConcurrentHashMap<Long, DownloadTaskEntity>()
    private val activeYtDlpProcessIds = ConcurrentHashMap<Long, String>()
    private val pausedFlags = ConcurrentHashMap<Long, Boolean>()
    private val canceledFlags = ConcurrentHashMap<Long, Boolean>()

    private val _activeCount = MutableStateFlow(0)
    val activeCount: StateFlow<Int> = _activeCount.asStateFlow()

    fun recoverInterruptedTasks() {
        scope.launch {
            val staleDownloading = downloadRepository.getDownloadingTasks()
            for (task in staleDownloading) {
                val partFile = storageManager.getPartialFile(task.id)
                if ((partFile.exists() && partFile.length() > 0L && task.supportsResume) || task.extractorFormatId != null) {
                    downloadRepository.updateStatus(task.id, DownloadStatus.PAUSED.key, null)
                } else {
                    downloadRepository.updateStatus(
                        task.id,
                        DownloadStatus.PAUSED.key,
                        "Paused after app restart"
                    )
                }
            }
            scheduleNext()
        }
    }

    suspend fun enqueueDownload(media: AnalyzedMedia, option: MediaOption): EnqueueResult {
        val existing = downloadRepository.findActiveDuplicate(option.downloadUrl, option.qualityLabel)
        if (existing != null) {
            return EnqueueResult.DuplicateActive
        }

        val settings = settingsRepository.getSnapshot()
        if (settings.wifiOnly && !isOnWifi()) {
            return EnqueueResult.WifiRequired
        }

        val fileName = FormatUtils.sanitizeFileName(media.title, option.format.ext)
        val entity = DownloadTaskEntity(
            sourceUrl = media.sourceUrl,
            mediaUrl = option.downloadUrl,
            title = media.title,
            fileName = fileName,
            platformId = media.platform.id,
            thumbnailUrl = media.thumbnailUrl,
            mediaType = option.mediaType.key,
            formatExt = option.format.ext,
            qualityLabel = option.qualityLabel,
            totalBytes = option.estimatedBytes,
            downloadedBytes = 0L,
            status = DownloadStatus.QUEUED.key,
            supportsResume = option.supportsRange,
            extractorFormatId = option.extractorFormatId,
            audioBitrateKbps = option.audioBitrateKbps,
            createdAt = System.currentTimeMillis()
        )
        val taskId = downloadRepository.insert(entity)
        scheduleNext()
        return EnqueueResult.Enqueued(taskId)
    }

    fun pauseDownload(taskId: Long) {
        pausedFlags[taskId] = true
        destroyYtDlpProcess(taskId)
        activeJobs[taskId]?.cancel()
        scope.launch {
            downloadRepository.updateStatus(taskId, DownloadStatus.PAUSED.key, null)
            activeTaskSnapshots.remove(taskId)
            refreshServiceNotification()
            scheduleNext()
        }
    }

    fun resumeDownload(taskId: Long) {
        scope.launch {
            val settings = settingsRepository.getSnapshot()
            if (settings.wifiOnly && !isOnWifi()) {
                downloadRepository.updateStatus(
                    taskId,
                    DownloadStatus.PAUSED.key,
                    "Waiting for Wi-Fi connection"
                )
                return@launch
            }
            pausedFlags.remove(taskId)
            canceledFlags.remove(taskId)
            downloadRepository.updateStatus(taskId, DownloadStatus.QUEUED.key, null)
            scheduleNext()
        }
    }

    fun retryDownload(taskId: Long) {
        scope.launch {
            pausedFlags.remove(taskId)
            canceledFlags.remove(taskId)
            val partFile = storageManager.getPartialFile(taskId)
            val task = downloadRepository.getById(taskId)
            if (task != null && !task.supportsResume && partFile.exists()) {
                partFile.delete()
            }
            downloadRepository.updateStatus(taskId, DownloadStatus.QUEUED.key, null)
            scheduleNext()
        }
    }

    fun cancelDownload(taskId: Long) {
        canceledFlags[taskId] = true
        destroyYtDlpProcess(taskId)
        activeJobs[taskId]?.cancel()
        scope.launch {
            storageManager.getPartialFile(taskId).delete()
            storageManager.cleanupYtDlpTempDir(taskId)
            activeTaskSnapshots.remove(taskId)
            downloadRepository.deleteById(taskId)
            refreshServiceNotification()
            scheduleNext()
        }
    }

    fun onConcurrencyLimitChanged() {
        scope.launch { scheduleNext() }
    }

    fun getPrimaryActiveTask(): DownloadTaskEntity? =
        activeTaskSnapshots.values.minByOrNull { it.createdAt }

    private fun destroyYtDlpProcess(taskId: Long) {
        val pid = activeYtDlpProcessIds.remove(taskId) ?: return
        runCatching { YoutubeDL.getInstance().destroyProcessById(pid) }
    }

    private suspend fun scheduleNext() {
        schedulerMutex.withLock {
            val settings = settingsRepository.getSnapshot()
            val maxConcurrent = settings.maxConcurrentDownloads.coerceIn(1, 4)
            val queued = downloadRepository.getQueuedTasks()

            for (task in queued) {
                if (activeJobs.size >= maxConcurrent) break
                if (activeJobs.containsKey(task.id)) continue

                if (settings.wifiOnly && !isOnWifi()) {
                    downloadRepository.updateStatus(
                        task.id,
                        DownloadStatus.PAUSED.key,
                        "Wi-Fi Only mode active"
                    )
                    continue
                }

                startTaskJob(task)
            }
            _activeCount.value = activeJobs.size
            if (activeJobs.isNotEmpty()) {
                DownloadService.start(context)
            } else {
                DownloadService.stop(context)
            }
        }
    }

    private fun startTaskJob(initialTask: DownloadTaskEntity) {
        val taskId = initialTask.id
        pausedFlags.remove(taskId)
        canceledFlags.remove(taskId)

        val job = scope.launch {
            try {
                if (!initialTask.extractorFormatId.isNullOrBlank()) {
                    executeYtDlpDownload(initialTask)
                } else {
                    executeDirectDownload(initialTask)
                }
            } catch (ce: CancellationException) {
                if (canceledFlags.remove(taskId) == true) {
                    storageManager.getPartialFile(taskId).delete()
                    storageManager.cleanupYtDlpTempDir(taskId)
                } else if (pausedFlags.remove(taskId) == true) {
                    downloadRepository.updateStatus(taskId, DownloadStatus.PAUSED.key, null)
                }
                throw ce
            } catch (e: Exception) {
                // If process threw because user paused or canceled, handle cleanly without error alert
                if (canceledFlags.remove(taskId) == true) {
                    storageManager.getPartialFile(taskId).delete()
                    storageManager.cleanupYtDlpTempDir(taskId)
                } else if (pausedFlags.remove(taskId) == true) {
                    downloadRepository.updateStatus(taskId, DownloadStatus.PAUSED.key, null)
                } else {
                    val cleanMsg = extractFriendlyError(e.message)
                    downloadRepository.updateStatus(taskId, DownloadStatus.FAILED.key, cleanMsg)
                    val settings = settingsRepository.getSnapshot()
                    if (settings.notificationsEnabled) {
                        val latest = downloadRepository.getById(taskId) ?: initialTask
                        notificationHelper.showDownloadFailedNotification(latest, cleanMsg)
                    }
                }
            } finally {
                activeYtDlpProcessIds.remove(taskId)
                activeJobs.remove(taskId)
                activeTaskSnapshots.remove(taskId)
                _activeCount.value = activeJobs.size
                refreshServiceNotification()
                scheduleNext()
            }
        }
        activeJobs[taskId] = job
    }

    private suspend fun executeYtDlpDownload(task: DownloadTaskEntity) {
        if (!ytDlpManager.ensureInitialized()) {
            throw IOException("Media download engine failed to initialize")
        }

        val tempDir = storageManager.getYtDlpTempDir(task.id)
        val initialTotal = task.totalBytes.takeIf { it > 0L } ?: -1L
        downloadRepository.updateProgress(
            id = task.id,
            downloadedBytes = task.downloadedBytes,
            totalBytes = initialTotal,
            speedBytesPerSec = 0L,
            etaSeconds = -1L,
            status = DownloadStatus.DOWNLOADING.key,
            supportsResume = true
        )
        activeTaskSnapshots[task.id] = task.copy(status = DownloadStatus.DOWNLOADING.key)
        refreshServiceNotification()

        val rawSelector = task.extractorFormatId.orEmpty()
        val producedFile: File = if (rawSelector.startsWith(YtDlpManager.MUX_PREFIX)) {
            val payload = rawSelector.removePrefix(YtDlpManager.MUX_PREFIX)
            val parts = payload.split(YtDlpManager.MUX_SEPARATOR, limit = 2)
            val videoSelector = parts.getOrNull(0).orEmpty().ifBlank { "bestvideo[ext=mp4]/bestvideo" }
            val audioSelector = parts.getOrNull(1).orEmpty().ifBlank { "bestaudio[ext=m4a]/bestaudio" }

            // Stage 1: Download video track (0% -> 82%)
            runSingleYtDlpStage(
                task = task,
                formatSelector = videoSelector,
                outputTemplate = File(tempDir, "video_track.%(ext)s").absolutePath,
                processId = "snaptube_task_${task.id}_v",
                progressBase = 0f,
                progressWeight = 0.82f,
                overallTotalBytes = initialTotal
            )
            val videoFile = findCompletedYtDlpOutput(tempDir, prefix = "video_track", preferredExt = task.formatExt)
                ?: throw IOException("Video stream could not be located after download")

            // If fallback stream already includes audio, skip audio stage & muxing
            if (NativeMediaMuxer.hasAudioTrack(videoFile)) {
                videoFile
            } else {
                // Stage 2: Download audio track (82% -> 96%)
                runSingleYtDlpStage(
                    task = task,
                    formatSelector = audioSelector,
                    outputTemplate = File(tempDir, "audio_track.%(ext)s").absolutePath,
                    processId = "snaptube_task_${task.id}_a",
                    progressBase = 82f,
                    progressWeight = 0.14f,
                    overallTotalBytes = initialTotal
                )
                val audioFile = findCompletedYtDlpOutput(tempDir, prefix = "audio_track", preferredExt = "m4a")
                    ?: throw IOException("Audio stream could not be located after download")

                // Stage 3: Fast native lossless Android MediaMuxer merge (96% -> 100%)
                val effectiveTotal = initialTotal.takeIf { it > 0L } ?: (videoFile.length() + audioFile.length())
                downloadRepository.updateProgress(
                    id = task.id,
                    downloadedBytes = (effectiveTotal * 97L) / 100L,
                    totalBytes = effectiveTotal,
                    speedBytesPerSec = 0L,
                    etaSeconds = 1L,
                    status = DownloadStatus.DOWNLOADING.key,
                    supportsResume = true
                )
                NativeMediaMuxer.mux(videoFile, audioFile, tempDir)
            }
        } else {
            val singleSelector = rawSelector.ifBlank {
                if (task.mediaTypeEnum == MediaType.AUDIO) "bestaudio[ext=m4a]/bestaudio/best"
                else "best[ext=mp4]/best"
            }
            runSingleYtDlpStage(
                task = task,
                formatSelector = singleSelector,
                outputTemplate = File(tempDir, "media.%(ext)s").absolutePath,
                processId = "snaptube_task_${task.id}",
                progressBase = 0f,
                progressWeight = 1.0f,
                overallTotalBytes = initialTotal
            )
            findCompletedYtDlpOutput(tempDir, prefix = "media", preferredExt = task.formatExt)
                ?: throw IOException("Downloaded file could not be located after processing")
        }

        if (pausedFlags[task.id] == true || canceledFlags[task.id] == true) {
            throw CancellationException("Download paused or canceled")
        }

        val actualExt = producedFile.extension.lowercase().ifBlank { task.formatExt }
        val actualFormat = MediaFormat.fromExtension(actualExt)
        val finalFileName = FormatUtils.sanitizeFileName(task.title, actualFormat.ext)
        val finalSize = producedFile.length().coerceAtLeast(0L)

        val settings = settingsRepository.getSnapshot()
        val saved = storageManager.saveCompletedFile(
            sourcePartFile = producedFile,
            fileName = finalFileName,
            format = actualFormat,
            safTreeUriString = settings.downloadFolderUri
        ).getOrThrow()

        storageManager.cleanupYtDlpTempDir(task.id)

        val completedAt = System.currentTimeMillis()
        downloadRepository.markCompleted(
            id = task.id,
            finalSize = finalSize,
            localUri = saved.first,
            fileName = saved.second,
            completedAt = completedAt
        )

        if (settings.notificationsEnabled) {
            val completedTask = task.copy(
                status = DownloadStatus.COMPLETED.key,
                downloadedBytes = finalSize,
                totalBytes = finalSize,
                localUri = saved.first,
                fileName = saved.second,
                formatExt = actualFormat.ext,
                completedAt = completedAt
            )
            notificationHelper.showDownloadCompletedNotification(completedTask)
        }
    }

    private fun runSingleYtDlpStage(
        task: DownloadTaskEntity,
        formatSelector: String,
        outputTemplate: String,
        processId: String,
        progressBase: Float,
        progressWeight: Float,
        overallTotalBytes: Long
    ) {
        activeYtDlpProcessIds[task.id] = processId
        val request = YoutubeDLRequest(task.sourceUrl).apply {
            addOption("--no-playlist")
            addOption("--no-mtime")
            addOption("--continue")
            addOption("--newline")
            addOption("--socket-timeout", "20")
            addOption("-f", formatSelector)
            addOption("-o", outputTemplate)
        }

        val lastEmitMs = AtomicLong(0L)
        val knownTotalBytes = AtomicLong(overallTotalBytes)
        val lastSpeedBytes = AtomicLong(0L)

        YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, line ->
            if (pausedFlags[task.id] == true || canceledFlags[task.id] == true) {
                return@execute
            }
            val now = System.currentTimeMillis()
            if (progressWeight >= 0.99f) {
                val parsedSize = parseSizeFromYtDlpLine(line)
                if (parsedSize > 0L) knownTotalBytes.set(parsedSize)
            } else if (knownTotalBytes.get() <= 0L) {
                val parsedSize = parseSizeFromYtDlpLine(line)
                if (parsedSize > 0L) knownTotalBytes.set(parsedSize)
            }
            val parsedSpeed = parseSpeedFromYtDlpLine(line)
            if (parsedSpeed > 0L) {
                lastSpeedBytes.set(parsedSpeed)
            }

            if (now - lastEmitMs.get() >= PROGRESS_THROTTLE_MS || progress >= 99.5f) {
                lastEmitMs.set(now)
                val stagePct = progress.coerceIn(0f, 100f)
                val overallPct = (progressBase + (stagePct * progressWeight)).coerceIn(0f, 99f)
                val effectiveTotal = knownTotalBytes.get().let { if (it > 0L) it else 100L }
                val effectiveDownloaded = if (knownTotalBytes.get() > 0L) {
                    ((overallPct / 100.0) * effectiveTotal).toLong().coerceIn(0L, effectiveTotal)
                } else {
                    overallPct.toLong()
                }
                val speed = lastSpeedBytes.get()
                val eta = etaInSeconds.takeIf { it >= 0L } ?: -1L

                val snapshot = task.copy(
                    downloadedBytes = effectiveDownloaded,
                    totalBytes = effectiveTotal,
                    speedBytesPerSec = speed,
                    etaSeconds = eta,
                    status = DownloadStatus.DOWNLOADING.key,
                    supportsResume = true
                )
                activeTaskSnapshots[task.id] = snapshot
                refreshServiceNotification()

                scope.launch {
                    downloadRepository.updateProgress(
                        id = task.id,
                        downloadedBytes = effectiveDownloaded,
                        totalBytes = effectiveTotal,
                        speedBytesPerSec = speed,
                        etaSeconds = eta,
                        status = DownloadStatus.DOWNLOADING.key,
                        supportsResume = true
                    )
                }
            }
        }

        if (pausedFlags[task.id] == true || canceledFlags[task.id] == true) {
            throw CancellationException("Download paused or canceled")
        }
    }

    private fun findCompletedYtDlpOutput(tempDir: File, prefix: String, preferredExt: String): File? {
        val files = tempDir.listFiles()?.filter { file ->
            file.isFile &&
                file.length() > 0L &&
                file.name.startsWith(prefix) &&
                !file.name.endsWith(".part", ignoreCase = true) &&
                !file.name.endsWith(".ytdl", ignoreCase = true) &&
                !file.name.endsWith(".temp", ignoreCase = true)
        }.orEmpty()
        if (files.isEmpty()) return null
        return files.firstOrNull { it.extension.equals(preferredExt, ignoreCase = true) }
            ?: files.maxByOrNull { it.length() }
    }

    private suspend fun executeDirectDownload(task: DownloadTaskEntity) {
        val partFile = storageManager.getPartialFile(task.id)
        var existingBytes = if (partFile.exists()) partFile.length() else 0L

        val requestBuilder = Request.Builder()
            .url(task.mediaUrl)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
            )

        if (existingBytes > 0L) {
            requestBuilder.header("Range", "bytes=$existingBytes-")
        }

        val call = okHttpClient.newCall(requestBuilder.build())
        call.execute().use { response ->
            if (!response.isSuccessful && response.code != 206) {
                if (response.code == 416 && existingBytes > 0L) {
                    partFile.delete()
                    existingBytes = 0L
                }
                throw IOException("Server returned HTTP ${response.code}")
            }

            val isResumed = response.code == 206 && existingBytes > 0L
            if (!isResumed && existingBytes > 0L) {
                partFile.delete()
                existingBytes = 0L
            }

            val body = response.body ?: throw IOException("Empty response body")
            val contentLength = body.contentLength()
            val totalBytes = when {
                isResumed && contentLength > 0L -> existingBytes + contentLength
                contentLength > 0L -> contentLength
                task.totalBytes > 0L -> task.totalBytes
                else -> -1L
            }
            val acceptsRange = response.code == 206 ||
                response.header("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true

            downloadRepository.updateProgress(
                id = task.id,
                downloadedBytes = existingBytes,
                totalBytes = totalBytes,
                speedBytesPerSec = 0L,
                etaSeconds = -1L,
                status = DownloadStatus.DOWNLOADING.key,
                supportsResume = acceptsRange
            )

            var downloaded = existingBytes
            var lastEmitTime = System.currentTimeMillis()
            var lastEmitBytes = downloaded
            var smoothedSpeed = 0L
            val buffer = ByteArray(16 * 1024)

            body.byteStream().use { input ->
                FileOutputStream(partFile, isResumed).use { output ->
                    while (true) {
                        if (pausedFlags[task.id] == true || canceledFlags[task.id] == true) {
                            call.cancel()
                            throw CancellationException("User paused or canceled")
                        }

                        val read = input.read(buffer)
                        if (read == -1) break

                        output.write(buffer, 0, read)
                        downloaded += read

                        val now = System.currentTimeMillis()
                        val elapsedMs = now - lastEmitTime
                        if (elapsedMs >= PROGRESS_THROTTLE_MS) {
                            val deltaBytes = downloaded - lastEmitBytes
                            val instantSpeed = (deltaBytes * 1000L) / elapsedMs.coerceAtLeast(1L)
                            smoothedSpeed = if (smoothedSpeed == 0L) {
                                instantSpeed
                            } else {
                                ((smoothedSpeed * 7) + (instantSpeed * 3)) / 10
                            }
                            val eta = if (totalBytes > downloaded && smoothedSpeed > 0L) {
                                (totalBytes - downloaded) / smoothedSpeed
                            } else {
                                -1L
                            }

                            downloadRepository.updateProgress(
                                id = task.id,
                                downloadedBytes = downloaded,
                                totalBytes = totalBytes,
                                speedBytesPerSec = smoothedSpeed,
                                etaSeconds = eta,
                                status = DownloadStatus.DOWNLOADING.key,
                                supportsResume = acceptsRange
                            )

                            val snapshot = task.copy(
                                downloadedBytes = downloaded,
                                totalBytes = totalBytes,
                                speedBytesPerSec = smoothedSpeed,
                                etaSeconds = eta,
                                status = DownloadStatus.DOWNLOADING.key,
                                supportsResume = acceptsRange
                            )
                            activeTaskSnapshots[task.id] = snapshot
                            refreshServiceNotification()

                            lastEmitTime = now
                            lastEmitBytes = downloaded
                        }
                    }
                    output.flush()
                }
            }

            val settings = settingsRepository.getSnapshot()
            val saved = storageManager.saveCompletedFile(
                sourcePartFile = partFile,
                fileName = task.fileName,
                format = task.formatEnum,
                safTreeUriString = settings.downloadFolderUri
            ).getOrThrow()

            val finalSize = if (downloaded > 0L) downloaded else totalBytes.coerceAtLeast(0L)
            val completedAt = System.currentTimeMillis()
            downloadRepository.markCompleted(
                id = task.id,
                finalSize = finalSize,
                localUri = saved.first,
                fileName = saved.second,
                completedAt = completedAt
            )

            if (settings.notificationsEnabled) {
                val completedTask = task.copy(
                    status = DownloadStatus.COMPLETED.key,
                    downloadedBytes = finalSize,
                    totalBytes = finalSize,
                    localUri = saved.first,
                    fileName = saved.second,
                    completedAt = completedAt
                )
                notificationHelper.showDownloadCompletedNotification(completedTask)
            }
        }
    }

    private fun parseSizeFromYtDlpLine(line: String): Long {
        val match = YTDLP_SIZE_REGEX.find(line) ?: return -1L
        val value = match.groupValues[1].toDoubleOrNull() ?: return -1L
        return convertUnitToBytes(value, match.groupValues[2])
    }

    private fun parseSpeedFromYtDlpLine(line: String): Long {
        val match = YTDLP_SPEED_REGEX.find(line) ?: return -1L
        val value = match.groupValues[1].toDoubleOrNull() ?: return -1L
        return convertUnitToBytes(value, match.groupValues[2])
    }

    private fun convertUnitToBytes(value: Double, unit: String): Long = when (unit.lowercase()) {
        "b" -> value.toLong()
        "kb", "kib" -> (value * 1024.0).toLong()
        "mb", "mib" -> (value * 1024.0 * 1024.0).toLong()
        "gb", "gib" -> (value * 1024.0 * 1024.0 * 1024.0).toLong()
        else -> value.toLong()
    }

    private fun extractFriendlyError(raw: String?): String {
        if (raw.isNullOrBlank()) return "Network error during download"
        val errLine = raw.lineSequence()
            .firstOrNull { it.contains("ERROR:", ignoreCase = true) }
            ?.substringAfter("ERROR:")
            ?.trim()
        return (errLine ?: raw).take(140)
    }

    private fun refreshServiceNotification() {
        val count = activeJobs.size
        if (count > 0) {
            notificationHelper.updateForegroundNotification(getPrimaryActiveTask(), count)
        }
    }

    fun isOnWifi(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    companion object {
        private const val PROGRESS_THROTTLE_MS = 400L
        private val YTDLP_SIZE_REGEX = Regex("""of\s+~?(\d+(?:\.\d+)?)\s*(GiB|MiB|KiB|GB|MB|KB|B)""", RegexOption.IGNORE_CASE)
        private val YTDLP_SPEED_REGEX = Regex("""at\s+(\d+(?:\.\d+)?)\s*(GiB|MiB|KiB|GB|MB|KB|B)/s""", RegexOption.IGNORE_CASE)
    }
}
