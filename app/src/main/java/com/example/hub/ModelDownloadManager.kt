package com.example.hub

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.StatFs
import com.example.data.local.DownloadTaskEntity
import com.example.data.local.InstalledModelEntity
import com.example.data.local.ModelRoleSlot
import com.example.data.local.SkyEncryptedPrefs
import com.example.data.repository.SkyRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Resumable Model Download Manager supporting:
 *  - HTTP Range (`bytes=<offset>-`) resumption across pause/cancel/restarts
 *  - Free-space verification (`StatFs`)
 *  - Wi-Fi-only guard when enabled in settings
 *  - Gated repository 401/403 detection ("Accept license on Hugging Face")
 *  - SHA-256 checksum verification
 *  - Local `.gguf` / `.cact` import via Storage Access Framework (SAF)
 */
class ModelDownloadManager(
    private val context: Context,
    private val repository: SkyRepository,
    private val encryptedPrefs: SkyEncryptedPrefs,
    private val modelsDir: File,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()

    init {
        modelsDir.mkdirs()
    }

    fun startOrResumeDownload(
        repoId: String,
        displayName: String,
        roleSlot: ModelRoleSlot,
        file: HubModelFile
    ) {
        val taskId = "$repoId/${file.fileName}"
        if (activeJobs[taskId]?.isActive == true) return

        val job = scope.launch {
            executeResumableDownload(
                taskId = taskId,
                repoId = repoId,
                displayName = displayName,
                roleSlot = roleSlot,
                file = file
            )
        }
        activeJobs[taskId] = job
    }

    fun pauseDownload(taskId: String) {
        activeJobs.remove(taskId)?.cancel()
        scope.launch {
            val existing = repository.getDownloadTask(taskId) ?: return@launch
            repository.upsertDownloadTask(
                existing.copy(
                    status = "PAUSED",
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    fun cancelAndDeleteDownload(taskId: String) {
        activeJobs.remove(taskId)?.cancel()
        scope.launch {
            val existing = repository.getDownloadTask(taskId)
            if (existing != null) {
                File(existing.targetFilePath).delete()
                File("${existing.targetFilePath}.part").delete()
                repository.deleteDownloadTask(taskId)
            }
        }
    }

    /**
     * Downloads the recommended starter chat model (SmolLM2 360M Instruct Q8_0, ~386 MB).
     * Nothing is fabricated: if the download fails the task shows FAILED with the reason and the
     * partial file is kept so it can be resumed.
     */
    fun downloadStarterPack(includeSmolLm2: Boolean = true) {
        if (!includeSmolLm2) return
        val hub = HuggingFaceHubClient(httpClient)
        val smolItem = hub.curatedStarterAndRecommended.firstOrNull {
            it.repoId.startsWith("HuggingFaceTB/SmolLM2-360M")
        } ?: return
        smolItem.recommendedFile?.let {
            startOrResumeDownload(smolItem.repoId, smolItem.displayName, smolItem.roleSlot, it)
        }
    }

    suspend fun importLocalModelUri(uri: Uri, fileNameHint: String): Result<InstalledModelEntity> =
        withContext(Dispatchers.IO) {
            try {
                val safeName = sanitizeFileName(fileNameHint)
                    .ifBlank { "imported_${System.currentTimeMillis()}.gguf" }
                val destFile = File(modelsDir, safeName)
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(destFile).use { output ->
                        input.copyTo(output, bufferSize = 65536)
                    }
                } ?: return@withContext Result.failure(
                    IllegalStateException("Could not open selected file URI")
                )

                val slot = ModelMetadataInspector.inferRoleSlot(safeName, "local/import")
                val meta = ModelMetadataInspector.inspectModelFile(destFile)
                val sha = ModelMetadataInspector.computeSha256(destFile)
                val entity = InstalledModelEntity(
                    modelId = "local/$safeName",
                    repoId = "local/import",
                    fileName = safeName,
                    displayName = safeName.substringBeforeLast("."),
                    roleSlot = slot.id,
                    localFilePath = destFile.absolutePath,
                    sizeBytes = destFile.length(),
                    sha256 = sha,
                    quantization = meta.quantization,
                    architecture = meta.architecture,
                    contextLength = meta.contextLength,
                    chatTemplate = meta.chatTemplate,
                    isActiveDefault = true
                )
                repository.registerInstalledModel(entity, makeDefault = true)
                Result.success(entity)
            } catch (e: Throwable) {
                Result.failure(e)
            }
        }

    private suspend fun executeResumableDownload(
        taskId: String,
        repoId: String,
        displayName: String,
        roleSlot: ModelRoleSlot,
        file: HubModelFile
    ) {
        val safeFileName = sanitizeFileName(file.fileName).ifBlank { "model_${System.currentTimeMillis()}.gguf" }
        val finalFile = File(modelsDir, safeFileName)
        val partFile = File(modelsDir, "$safeFileName.part")

        val settings = encryptedPrefs.settings.value
        if (settings.wifiOnlyDownloads && !isOnUnmeteredWifi()) {
            repository.upsertDownloadTask(
                DownloadTaskEntity(
                    taskId = taskId,
                    repoId = repoId,
                    fileName = file.fileName,
                    displayName = displayName,
                    roleSlot = roleSlot.id,
                    downloadUrl = file.downloadUrl,
                    targetFilePath = finalFile.absolutePath,
                    totalBytes = file.sizeBytes,
                    downloadedBytes = if (partFile.exists()) partFile.length() else 0L,
                    expectedSha256 = file.sha256,
                    status = "PAUSED",
                    errorMessage = "Paused: Waiting for Wi-Fi connection"
                )
            )
            return
        }

        // Check available disk space
        val existingBytes = if (partFile.exists()) partFile.length() else 0L
        val remainingBytes = (file.sizeBytes - existingBytes).coerceAtLeast(0L)
        if (!hasEnoughFreeDiskSpace(remainingBytes)) {
            repository.upsertDownloadTask(
                DownloadTaskEntity(
                    taskId = taskId,
                    repoId = repoId,
                    fileName = file.fileName,
                    displayName = displayName,
                    roleSlot = roleSlot.id,
                    downloadUrl = file.downloadUrl,
                    targetFilePath = finalFile.absolutePath,
                    totalBytes = file.sizeBytes,
                    downloadedBytes = existingBytes,
                    expectedSha256 = file.sha256,
                    status = "FAILED",
                    errorMessage = "Insufficient free storage space on device"
                )
            )
            return
        }

        var currentTask = DownloadTaskEntity(
            taskId = taskId,
            repoId = repoId,
            fileName = file.fileName,
            displayName = displayName,
            roleSlot = roleSlot.id,
            downloadUrl = file.downloadUrl,
            targetFilePath = finalFile.absolutePath,
            totalBytes = file.sizeBytes,
            downloadedBytes = existingBytes,
            expectedSha256 = file.sha256,
            status = "DOWNLOADING",
            errorMessage = null
        )
        repository.upsertDownloadTask(currentTask)

        try {
            val reqBuilder = Request.Builder().url(file.downloadUrl).get()
            val token = encryptedPrefs.getHfToken()
            val isHfHost = resolveHost(file.downloadUrl).let { h ->
                h == "huggingface.co" || h.endsWith(".huggingface.co") || h == "hf.co" || h.endsWith(".hf.co")
            }
            if (!file.downloadUrl.startsWith("https://")) {
                failTask(currentTask, "Refusing non-HTTPS download URL")
                return
            }
            if (token.isNotBlank() && isHfHost) {
                reqBuilder.header("Authorization", "Bearer $token")
            }
            if (existingBytes > 0L) {
                reqBuilder.header("Range", "bytes=$existingBytes-")
            }

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) {
                    repository.upsertDownloadTask(
                        currentTask.copy(
                            status = "GATED_403",
                            errorMessage = "Gated model: Accept license at huggingface.co/$repoId and retry."
                        )
                    )
                    return
                }

                if (!resp.isSuccessful && resp.code != 206) {
                    failTask(currentTask, "Download failed: HTTP ${resp.code}. Check the connection and try again.")
                    return
                }

                val isResumed = resp.code == 206 && existingBytes > 0L
                val contentLen = resp.body?.contentLength() ?: -1L
                val totalExpected = when {
                    isResumed && contentLen > 0 -> existingBytes + contentLen
                    contentLen > 0 -> contentLen
                    else -> file.sizeBytes
                }

                RandomAccessFile(partFile, "rw").use { raf ->
                    if (isResumed) {
                        raf.seek(existingBytes)
                    } else {
                        raf.setLength(0L)
                        raf.seek(0L)
                    }

                    val bodyStream = resp.body?.byteStream()
                        ?: throw IllegalStateException("Empty HTTP response body")
                    val buffer = ByteArray(65536)
                    var downloaded = if (isResumed) existingBytes else 0L
                    var lastReportTime = 0L

                    var read = bodyStream.read(buffer)
                    while (read != -1) {
                        raf.write(buffer, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastReportTime >= 250L) {
                            lastReportTime = now
                            currentTask = currentTask.copy(
                                totalBytes = totalExpected,
                                downloadedBytes = downloaded,
                                status = "DOWNLOADING",
                                updatedAt = now
                            )
                            repository.upsertDownloadTask(currentTask)
                        }
                        read = bodyStream.read(buffer)
                    }
                }

                // Verify: complete length, container magic, optional SHA-256
                repository.upsertDownloadTask(currentTask.copy(status = "VERIFYING"))
                if (totalExpected > 0L && contentLen > 0L && partFile.length() < totalExpected) {
                    failTask(currentTask, "Connection dropped before the file finished. Tap retry to resume.")
                    return
                }
                if (file.fileName.endsWith(".gguf", ignoreCase = true) && !hasGgufMagic(partFile)) {
                    partFile.delete()
                    failTask(currentTask, "Downloaded file is not a valid GGUF model.")
                    return
                }
                val computedSha = ModelMetadataInspector.computeSha256(partFile)
                if (!file.sha256.isNullOrBlank() &&
                    !file.sha256.equals(computedSha, ignoreCase = true)
                ) {
                    partFile.delete()
                    failTask(currentTask, "SHA-256 checksum mismatch. The partial file was deleted; retry the download.")
                    return
                }

                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    partFile.copyTo(finalFile, overwrite = true)
                    partFile.delete()
                }

                val meta = ModelMetadataInspector.inspectModelFile(finalFile)
                val installed = InstalledModelEntity(
                    modelId = "$repoId:${file.fileName}",
                    repoId = repoId,
                    fileName = file.fileName,
                    displayName = displayName,
                    roleSlot = roleSlot.id,
                    localFilePath = finalFile.absolutePath,
                    sizeBytes = finalFile.length(),
                    sha256 = computedSha,
                    quantization = meta.quantization,
                    architecture = meta.architecture,
                    contextLength = meta.contextLength,
                    chatTemplate = meta.chatTemplate,
                    isActiveDefault = true
                )
                repository.registerInstalledModel(installed, makeDefault = true)
                repository.upsertDownloadTask(
                    currentTask.copy(
                        downloadedBytes = finalFile.length(),
                        totalBytes = finalFile.length(),
                        status = "COMPLETED",
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            failTask(currentTask, "Download interrupted: ${t.message ?: t.javaClass.simpleName}. Tap retry to resume.")
        } finally {
            activeJobs.remove(taskId)
        }
    }

    private suspend fun failTask(task: DownloadTaskEntity, message: String) {
        repository.upsertDownloadTask(
            task.copy(
                status = "FAILED",
                errorMessage = message,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    private fun hasGgufMagic(f: File): Boolean = try {
        RandomAccessFile(f, "r").use { raf ->
            val m = ByteArray(4)
            raf.readFully(m)
            m[0] == 'G'.code.toByte() && m[1] == 'G'.code.toByte() &&
                m[2] == 'U'.code.toByte() && m[3] == 'F'.code.toByte()
        }
    } catch (_: Throwable) {
        false
    }

    private fun resolveHost(url: String): String = try {
        java.net.URI(url).host?.lowercase() ?: ""
    } catch (_: Throwable) {
        ""
    }

    /** Keeps only a plain file name: no directories, no "..", no hidden dot-files, bounded length. */
    private fun sanitizeFileName(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = base.replace(Regex("[^A-Za-z0-9._()\\- ]"), "_").trim().trimStart('.')
        return cleaned.take(160)
    }

    private fun hasEnoughFreeDiskSpace(requiredBytes: Long): Boolean {
        return try {
            val stat = StatFs(modelsDir.absolutePath)
            val freeBytes = stat.availableBlocksLong * stat.blockSizeLong
            freeBytes > (requiredBytes + 50L * 1024L * 1024L)
        } catch (_: Throwable) {
            true
        }
    }

    private fun isOnUnmeteredWifi(): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return true
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        } catch (_: Throwable) {
            true
        }
    }

    companion object {
        fun computeResumeByteOffset(existingFileBytes: Long, totalExpectedBytes: Long): Long {
            if (existingFileBytes <= 0L) return 0L
            if (totalExpectedBytes > 0L && existingFileBytes >= totalExpectedBytes) {
                return totalExpectedBytes
            }
            return existingFileBytes
        }
    }
}
