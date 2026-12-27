package com.example.hub

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.StatFs
import android.util.Log
import com.example.data.local.DownloadTaskEntity
import com.example.data.local.InstalledModelEntity
import com.example.data.local.ModelRoleSlot
import com.example.data.local.SkyEncryptedPrefs
import com.example.data.repository.SkyRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Resumable Model Download Manager supporting:
 *  - Collision-free deterministic filenames (H2)
 *  - Atomic single-flight job tracking + instant OkHttp socket cancellation (H4, H7)
 *  - Verified HTTP Range (`Content-Range` + `If-Range` ETag + 416 recovery, H5)
 *  - HTTPS-only manual redirect loop keeping Bearer tokens strictly on HF hosts (H16)
 *  - Backup-safe final file replacement (H6)
 *  - Non-destructive cancel on COMPLETED tasks (H3)
 *  - Fail-closed Wi-Fi-only and disk-space guards (H14, H15)
 */
class ModelDownloadManager(
    context: Context,
    private val repository: SkyRepository,
    private val encryptedPrefs: SkyEncryptedPrefs,
    private val modelsDir: File,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
) {
    private val appContext: Context = context.applicationContext
    private val handler = CoroutineExceptionHandler { _, t ->
        Log.e(TAG, "Unhandled download manager error", t)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val activeCalls = ConcurrentHashMap<String, Call>()

    fun startOrResumeDownload(
        repoId: String,
        displayName: String,
        roleSlot: ModelRoleSlot,
        file: HubModelFile
    ) {
        val taskId = "$repoId/${file.fileName}"
        val placeholder = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            executeResumableDownload(
                taskId = taskId,
                repoId = repoId,
                displayName = displayName,
                roleSlot = roleSlot,
                file = file
            )
        }
        // H4: Atomic putIfAbsent guarantees only one coroutine per taskId ever runs.
        val existing = activeJobs.putIfAbsent(taskId, placeholder)
        if (existing != null && existing.isActive) {
            placeholder.cancel()
            return
        }
        if (existing != null && !activeJobs.replace(taskId, existing, placeholder)) {
            placeholder.cancel()
            return
        }
        placeholder.invokeOnCompletion {
            activeJobs.remove(taskId, placeholder)
        }
        placeholder.start()
    }

    fun pauseDownload(taskId: String) {
        activeCalls.remove(taskId)?.cancel()
        val prevJob = activeJobs.remove(taskId)
        prevJob?.cancel()
        scope.launch {
            try {
                prevJob?.cancelAndJoin()
                val existing = repository.getDownloadTask(taskId) ?: return@launch
                if (existing.status == "COMPLETED") return@launch
                repository.upsertDownloadTask(
                    existing.copy(
                        status = "PAUSED",
                        updatedAt = System.currentTimeMillis()
                    )
                )
            } catch (t: Throwable) {
                Log.w(TAG, "pauseDownload failed for $taskId", t)
            }
        }
    }

    fun cancelAndDeleteDownload(taskId: String) {
        activeCalls.remove(taskId)?.cancel()
        val prevJob = activeJobs.remove(taskId)
        prevJob?.cancel()
        scope.launch {
            try {
                prevJob?.cancelAndJoin()
                val existing = repository.getDownloadTask(taskId) ?: return@launch
                // H3: Never delete an already-installed COMPLETED model file when dismissing history.
                if (existing.status != "COMPLETED") {
                    safeDeleteIfInsideModelsDir(File("${existing.targetFilePath}.part"))
                    safeDeleteIfInsideModelsDir(File("${existing.targetFilePath}.etag"))
                }
                repository.deleteDownloadTask(taskId)
            } catch (t: Throwable) {
                Log.w(TAG, "cancelAndDeleteDownload failed for $taskId", t)
            }
        }
    }

    /** VC3: Cancels all active downloads and sockets (used during wipeAllAppData). */
    fun cancelAll() {
        val calls = activeCalls.values.toList()
        activeCalls.clear()
        calls.forEach { it.cancel() }
        val jobs = activeJobs.values.toList()
        activeJobs.clear()
        jobs.forEach { it.cancel() }
    }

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

    /**
     * H8: Safe local SAF model import: checks extension, disk space, writes to temp `.part`,
     * validates non-empty & magic bytes, computes SHA-256, replaces atomically, and preserves
     * an existing default model unless the slot is empty.
     */
    suspend fun importLocalModelUri(uri: Uri, fileNameHint: String): Result<InstalledModelEntity> =
        withContext(Dispatchers.IO) {
            val safeName = sanitizeFileName(fileNameHint)
            val lower = safeName.lowercase(Locale.ROOT)
            if (!lower.endsWith(".gguf") && !lower.endsWith(".cact")) {
                return@withContext Result.failure(
                    IllegalArgumentException("Only .gguf and .cact model files are supported.")
                )
            }
            modelsDir.mkdirs()
            val taskKey = "local/import/$safeName"
            val diskName = "${shortHash(taskKey)}_$safeName"
            val destFile = File(modelsDir, diskName)
            val partFile = File(modelsDir, "$diskName.part")
            val bakFile = File(modelsDir, "$diskName.bak")

            try {
                val reportedSize = try {
                    appContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                } catch (_: Throwable) {
                    -1L
                }
                if (reportedSize > 0L && !hasEnoughFreeDiskSpace(reportedSize)) {
                    return@withContext Result.failure(
                        IllegalStateException("Insufficient free storage space on device.")
                    )
                }

                appContext.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buf = ByteArray(65536)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n == -1) break
                            output.write(buf, 0, n)
                        }
                    }
                } ?: return@withContext Result.failure(
                    IllegalStateException("Could not open selected file URI.")
                )

                if (partFile.length() < 24L) {
                    partFile.delete()
                    return@withContext Result.failure(IllegalStateException("Selected file is empty or too small."))
                }
                if (lower.endsWith(".gguf") && !hasMagic(partFile, "GGUF")) {
                    partFile.delete()
                    return@withContext Result.failure(IllegalArgumentException("Selected file is not a valid GGUF model."))
                }
                if (lower.endsWith(".cact") && !hasMagic(partFile, "CACT")) {
                    partFile.delete()
                    return@withContext Result.failure(IllegalArgumentException("Selected file is not a valid .cact model."))
                }

                val sha = ModelMetadataInspector.computeSha256(partFile)
                val meta = ModelMetadataInspector.inspectModelFile(partFile)
                val slot = ModelMetadataInspector.inferRoleSlot(safeName, "local/import")
                replaceFileAtomically(partFile, destFile, bakFile)

                val makeDefault = repository.getActiveModelForRole(slot) == null
                val entity = InstalledModelEntity(
                    modelId = "local/$diskName",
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
                    isActiveDefault = makeDefault
                )
                repository.registerInstalledModel(entity, makeDefault = makeDefault)
                Result.success(entity)
            } catch (ce: CancellationException) {
                partFile.delete()
                throw ce
            } catch (e: Exception) {
                partFile.delete()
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
        modelsDir.mkdirs()
        // H2: Include a short hash of taskId so identical basenames from different repos/subdirs never collide.
        val safeBase = sanitizeFileName(file.fileName).ifBlank { "model.gguf" }
        val uniqueDiskName = "${shortHash(taskId)}_$safeBase"
        val finalFile = File(modelsDir, uniqueDiskName)
        val partFile = File(modelsDir, "$uniqueDiskName.part")
        val etagFile = File(modelsDir, "$uniqueDiskName.etag")
        val bakFile = File(modelsDir, "$uniqueDiskName.bak")

        val parsedUrl = file.downloadUrl.toHttpUrlOrNull()
        if (parsedUrl == null || !parsedUrl.isHttps) {
            val badTask = DownloadTaskEntity(
                taskId = taskId,
                repoId = repoId,
                fileName = file.fileName,
                displayName = displayName,
                roleSlot = roleSlot.id,
                downloadUrl = file.downloadUrl,
                targetFilePath = finalFile.absolutePath,
                totalBytes = file.sizeBytes.coerceAtLeast(0L),
                downloadedBytes = 0L,
                expectedSha256 = file.sha256,
                status = "FAILED",
                errorMessage = "Refusing invalid or non-HTTPS download URL."
            )
            repository.upsertDownloadTask(badTask)
            return
        }

        val settings = encryptedPrefs.settings.value
        val existingBytes = if (partFile.exists()) partFile.length() else 0L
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
                    totalBytes = file.sizeBytes.coerceAtLeast(0L),
                    downloadedBytes = existingBytes,
                    expectedSha256 = file.sha256,
                    status = "PAUSED",
                    errorMessage = "Paused: Waiting for unmetered Wi-Fi connection"
                )
            )
            return
        }

        val remainingBytes = (file.sizeBytes.coerceAtLeast(0L) - existingBytes).coerceAtLeast(0L)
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
                    totalBytes = file.sizeBytes.coerceAtLeast(0L),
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
            totalBytes = file.sizeBytes.coerceAtLeast(0L),
            downloadedBytes = existingBytes,
            expectedSha256 = file.sha256,
            status = "DOWNLOADING",
            errorMessage = null
        )
        repository.upsertDownloadTask(currentTask)

        val activeCallRef = java.util.concurrent.atomic.AtomicReference<Call?>(null)
        var renamed = false
        try {
            var attemptOffset = existingBytes
            var retriedAfter416 = false

            while (true) {
                currentCoroutineContext().ensureActive()
                val storedValidator = if (attemptOffset > 0L && etagFile.isFile) {
                    try { etagFile.readText().trim().takeIf { it.isNotEmpty() } } catch (_: Throwable) { null }
                } else {
                    null
                }
                val token = encryptedPrefs.getHfToken()

                executeWithSafeHttpsRedirects(
                    taskId = taskId,
                    initialUrl = parsedUrl,
                    bearerToken = token,
                    rangeOffset = if (attemptOffset > 0L && storedValidator != null) attemptOffset else 0L,
                    ifRangeValidator = storedValidator,
                    callRef = activeCallRef
                ).use { resp ->
                    val onHfHost = isExactHfHost(resp.request.url.host)
                    if (resp.code == 401) {
                        failTask(currentTask, "Authentication failed (HTTP 401). Check your Hugging Face token and retry.")
                        return
                    }
                    if (resp.code == 403) {
                        if (onHfHost) {
                            repository.upsertDownloadTask(
                                currentTask.copy(
                                    status = "GATED_403",
                                    errorMessage = "Gated model: Accept license at huggingface.co/$repoId and retry.",
                                    updatedAt = System.currentTimeMillis()
                                )
                            )
                        } else {
                            failTask(currentTask, "CDN denied access (HTTP 403). Retry in a moment.")
                        }
                        return
                    }
                    // H5: Recover cleanly from HTTP 416 by discarding stale .part and retrying once.
                    if (resp.code == 416 && !retriedAfter416) {
                        retriedAfter416 = true
                        partFile.delete()
                        etagFile.delete()
                        attemptOffset = 0L
                        currentTask = currentTask.copy(downloadedBytes = 0L, updatedAt = System.currentTimeMillis())
                        continue
                    }
                    // H22: Accept only 200 or 206.
                    if (resp.code != 200 && resp.code != 206) {
                        failTask(currentTask, "Download failed: HTTP ${resp.code}. Check the connection and try again.")
                        return
                    }

                    val requestedOffset = if (attemptOffset > 0L && storedValidator != null) attemptOffset else 0L
                    var isResumed = false
                    var contentRangeTotal = -1L
                    if (resp.code == 206) {
                        val cr = resp.header("Content-Range")
                        val parsedCr = parseContentRange(cr)
                        if (parsedCr != null && parsedCr.first == requestedOffset) {
                            isResumed = requestedOffset > 0L
                            contentRangeTotal = parsedCr.second
                        } else if (!retriedAfter416) {
                            // Server sent mismatched Content-Range: restart cleanly from byte 0.
                            partFile.delete()
                            etagFile.delete()
                            attemptOffset = 0L
                            retriedAfter416 = true
                            continue
                        } else {
                            failTask(currentTask, "Server returned invalid HTTP 206 Content-Range header.")
                            return
                        }
                    }

                    val contentLen = resp.body?.contentLength() ?: -1L
                    // H15: Re-check free disk space on HTTP 200 fallback when starting from 0.
                    if (!isResumed && contentLen > 0L && !hasEnoughFreeDiskSpace(contentLen)) {
                        failTask(currentTask, "Insufficient free storage space for ${contentLen / (1024 * 1024)} MB download.")
                        return
                    }

                    val totalExpected = when {
                        contentRangeTotal > 0L -> contentRangeTotal
                        isResumed && contentLen > 0L ->
                            if (requestedOffset <= Long.MAX_VALUE - contentLen) requestedOffset + contentLen else -1L
                        contentLen > 0L -> contentLen
                        else -> file.sizeBytes.coerceAtLeast(0L)
                    }

                    // Persist ETag / Last-Modified validator for safe future Range resume.
                    val newValidator = resp.header("ETag")?.takeIf { it.isNotBlank() && !it.startsWith("W/") }
                        ?: resp.header("Last-Modified")?.takeIf { it.isNotBlank() }
                    if (!newValidator.isNullOrBlank()) {
                        try { etagFile.writeText(newValidator) } catch (_: Throwable) {}
                    } else if (!isResumed) {
                        etagFile.delete()
                    }

                    var downloaded = if (isResumed) requestedOffset else 0L
                    RandomAccessFile(partFile, "rw").use { raf ->
                        if (isResumed) {
                            raf.seek(requestedOffset)
                        } else {
                            raf.setLength(0L)
                            raf.seek(0L)
                        }

                        val bodyStream = resp.body?.byteStream()
                            ?: throw IllegalStateException("Empty HTTP response body")
                        val buffer = ByteArray(65536)
                        var lastReportTime = 0L

                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = bodyStream.read(buffer)
                            if (read == -1) break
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
                        }
                    }

                    currentTask = currentTask.copy(
                        totalBytes = totalExpected,
                        downloadedBytes = partFile.length(),
                        status = "VERIFYING",
                        updatedAt = System.currentTimeMillis()
                    )
                    repository.upsertDownloadTask(currentTask)

                    // H13: Verify non-empty, exact length (when known), container magic, and SHA-256.
                    val actualLen = partFile.length()
                    if (actualLen <= 0L) {
                        partFile.delete()
                        etagFile.delete()
                        failTask(currentTask.copy(downloadedBytes = 0L), "Downloaded file is empty.")
                        return
                    }
                    if (totalExpected > 0L && actualLen != totalExpected) {
                        failTask(currentTask, "Connection dropped before the file finished ($actualLen / $totalExpected bytes). Tap retry to resume.")
                        return
                    }
                    if (file.fileName.endsWith(".gguf", ignoreCase = true) && !hasMagic(partFile, "GGUF")) {
                        partFile.delete()
                        etagFile.delete()
                        failTask(currentTask.copy(downloadedBytes = 0L), "Downloaded file is not a valid GGUF model.")
                        return
                    }
                    if (file.fileName.endsWith(".cact", ignoreCase = true) && !hasMagic(partFile, "CACT")) {
                        partFile.delete()
                        etagFile.delete()
                        failTask(currentTask.copy(downloadedBytes = 0L), "Downloaded file is not a valid .cact model.")
                        return
                    }
                    val computedSha = ModelMetadataInspector.computeSha256(partFile)
                    if (!file.sha256.isNullOrBlank() &&
                        !file.sha256.equals(computedSha, ignoreCase = true)
                    ) {
                        partFile.delete()
                        etagFile.delete()
                        failTask(currentTask.copy(downloadedBytes = 0L), "SHA-256 checksum mismatch. Partial file removed; retry download.")
                        return
                    }

                    // H6: Inspect metadata before replacing, then move atomically with .bak rollback.
                    val meta = ModelMetadataInspector.inspectModelFile(partFile)
                    replaceFileAtomically(partFile, finalFile, bakFile)
                    renamed = true
                    etagFile.delete()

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
                            errorMessage = null,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                    return
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (!currentCoroutineContext().isActive ||
                (t is IOException && activeCallRef.get()?.isCanceled() == true) ||
                activeCallRef.get()?.isCanceled() == true
            ) {
                return
            }
            val msg = if (renamed) {
                "Model saved, but registration failed: ${t.message ?: t.javaClass.simpleName}"
            } else {
                "Download interrupted: ${t.message ?: t.javaClass.simpleName}. Tap retry to resume."
            }
            try {
                failTask(currentTask.copy(downloadedBytes = if (renamed) finalFile.length() else partFile.length()), msg)
            } catch (_: Throwable) {
            }
        } finally {
            activeCallRef.get()?.let { activeCalls.remove(taskId, it) }
        }
    }

    /**
     * H16: Follows only HTTPS redirects (max 5 hops) and attaches Bearer tokens exclusively
     * to exact `huggingface.co` / `hf.co` hosts (never wildcard subdomains or CDN hosts).
     */
    private fun executeWithSafeHttpsRedirects(
        taskId: String,
        initialUrl: okhttp3.HttpUrl,
        bearerToken: String,
        rangeOffset: Long,
        ifRangeValidator: String?,
        callRef: java.util.concurrent.atomic.AtomicReference<Call?>
    ): Response {
        var currentUrl = initialUrl
        val safeToken = bearerToken.trim().takeIf {
            it.isNotEmpty() && it.none { c -> c.code < 0x21 || c.code > 0x7E }
        }

        for (hop in 0..MAX_REDIRECTS) {
            if (!currentUrl.isHttps) {
                throw IllegalStateException("Refusing non-HTTPS redirect target")
            }
            val reqBuilder = Request.Builder()
                .url(currentUrl)
                .header("Accept-Encoding", "identity") // H24
                .get()
            if (safeToken != null && isExactHfHost(currentUrl.host)) {
                reqBuilder.header("Authorization", "Bearer $safeToken")
            }
            if (rangeOffset > 0L) {
                reqBuilder.header("Range", "bytes=$rangeOffset-")
                if (!ifRangeValidator.isNullOrBlank()) {
                    reqBuilder.header("If-Range", ifRangeValidator)
                }
            }
            val call = httpClient.newCall(reqBuilder.build())
            callRef.set(call)
            activeCalls[taskId] = call
            val resp = call.execute()
            if (resp.code in intArrayOf(301, 302, 303, 307, 308)) {
                val loc = resp.header("Location")
                resp.close()
                if (loc.isNullOrBlank() || hop == MAX_REDIRECTS) {
                    throw IllegalStateException("Invalid or too many HTTP redirects")
                }
                val nextUrl = currentUrl.resolve(loc)
                    ?: throw IllegalStateException("Malformed redirect URL")
                if (!nextUrl.isHttps) {
                    throw IllegalStateException("Refusing HTTPS-to-HTTP redirect downgrade")
                }
                currentUrl = nextUrl
                continue
            }
            return resp
        }
        throw IllegalStateException("Exceeded maximum redirect count")
    }

    private fun parseContentRange(header: String?): Pair<Long, Long>? {
        if (header.isNullOrBlank()) return null
        val m = CONTENT_RANGE_RE.matchEntire(header.trim()) ?: return null
        val start = m.groupValues[1].toLongOrNull() ?: return null
        val total = m.groupValues[3].toLongOrNull() ?: -1L
        return start to total
    }

    private fun replaceFileAtomically(source: File, target: File, backup: File) {
        if (backup.exists()) backup.delete()
        val hadTarget = target.exists()
        if (hadTarget && !target.renameTo(backup)) {
            if (!hasEnoughFreeDiskSpace(target.length())) {
                throw IllegalStateException("Insufficient free storage space to safely replace existing model.")
            }
            target.copyTo(backup, overwrite = true)
            if (!target.delete()) {
                throw IllegalStateException("Could not replace existing model file")
            }
        }
        var copyStarted = false
        try {
            if (!source.renameTo(target)) {
                if (!hasEnoughFreeDiskSpace(source.length())) {
                    throw IllegalStateException("Insufficient free storage space to move model file into place.")
                }
                copyStarted = true
                source.copyTo(target, overwrite = true)
                source.delete()
            }
            if (backup.exists()) backup.delete()
        } catch (t: Throwable) {
            if (copyStarted && target.exists()) {
                target.delete()
            }
            if (backup.exists() && !target.exists()) {
                backup.renameTo(target)
            }
            throw t
        }
    }

    private fun safeDeleteIfInsideModelsDir(file: File) {
        try {
            val base = modelsDir.canonicalFile
            val target = file.canonicalFile
            if (target.path.startsWith(base.path + File.separator) && target.exists()) {
                target.delete()
            }
        } catch (_: Throwable) {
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

    private fun hasMagic(f: File, expectedAscii: String): Boolean = try {
        RandomAccessFile(f, "r").use { raf ->
            if (raf.length() < expectedAscii.length) return false
            val m = ByteArray(expectedAscii.length)
            raf.readFully(m)
            String(m, Charsets.US_ASCII) == expectedAscii
        }
    } catch (_: Throwable) {
        false
    }

    private fun isExactHfHost(host: String): Boolean {
        val h = host.lowercase(Locale.ROOT)
        return h == "huggingface.co" || h == "hf.co"
    }

    /** H25: Keeps only safe filename characters and preserves file extension when truncating. */
    private fun sanitizeFileName(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = base.replace(Regex("[^A-Za-z0-9._()\\- ]"), "_").trim().trimStart('.')
        if (cleaned.length <= 140) return cleaned
        val ext = cleaned.substringAfterLast('.', "")
        return if (ext.isNotEmpty() && ext.length <= 10) {
            val stemMax = 140 - ext.length - 1
            cleaned.substringBeforeLast('.').take(stemMax) + "." + ext
        } else {
            cleaned.take(140)
        }
    }

    private fun shortHash(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(6).joinToString("") { "%02x".format(it) }
    }

    // H15: Fail closed and guard Long overflow.
    private fun hasEnoughFreeDiskSpace(requiredBytes: Long): Boolean {
        return try {
            val stat = StatFs(modelsDir.absolutePath)
            val freeBytes = stat.availableBlocksLong * stat.blockSizeLong
            val margin = 50L * 1024L * 1024L
            val needed = requiredBytes.coerceAtLeast(0L)
            freeBytes > margin && (freeBytes - margin) > needed
        } catch (_: Throwable) {
            false
        }
    }

    // H14: Fail closed when ConnectivityManager is unavailable or throws.
    private fun isOnUnmeteredWifi(): Boolean {
        return try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        } catch (_: Throwable) {
            false
        }
    }

    companion object {
        private const val TAG = "ModelDownloadManager"
        private const val MAX_REDIRECTS = 5
        private val CONTENT_RANGE_RE = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)

        // H39: Return 0 when existing >= total so Range resume doesn't trigger HTTP 416.
        fun computeResumeByteOffset(existingFileBytes: Long, totalExpectedBytes: Long): Long {
            if (existingFileBytes <= 0L) return 0L
            if (totalExpectedBytes > 0L && existingFileBytes >= totalExpectedBytes) {
                return 0L
            }
            return existingFileBytes
        }
    }
}
