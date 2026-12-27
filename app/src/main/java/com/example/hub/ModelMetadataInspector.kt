package com.example.hub

import android.app.ActivityManager
import android.content.Context
import com.example.data.local.ModelRoleSlot
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale

enum class RamFitBadge(val label: String, val description: String) {
    FITS("Fits", "Runs comfortably in available RAM"),
    TIGHT("Tight", "Close to available RAM limit; background apps may close"),
    TOO_BIG("Too Big", "Exceeds safe RAM budget for this device")
}

data class GgufHeaderMetadata(
    val isValidGguf: Boolean,
    val version: Int,
    val tensorCount: Long,
    val kvCount: Long,
    val architecture: String,
    val contextLength: Int,
    val quantization: String,
    val chatTemplate: String
)

/**
 * Inspects real binary `.gguf` and `.cact` files on disk, computes SHA-256 checksums,
 * and calculates RAM-fit compatibility badges using Android's ActivityManager.MemoryInfo.
 */
object ModelMetadataInspector {

    fun evaluateRamFit(context: Context, modelSizeBytes: Long): RamFitBadge {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val totalRam = if (memInfo.totalMem > 0L) memInfo.totalMem else 6L * 1024L * 1024L * 1024L
        return evaluateRamFitForTotalBytes(totalRam, modelSizeBytes)
    }

    // H41: Guard invalid non-positive RAM or negative model size.
    fun evaluateRamFitForTotalBytes(totalRamBytes: Long, modelSizeBytes: Long): RamFitBadge {
        if (totalRamBytes <= 0L || modelSizeBytes < 0L) return RamFitBadge.TOO_BIG
        val requiredBytes = modelSizeBytes.toDouble() * 1.25
        val comfortableBudget = totalRamBytes.toDouble() * 0.42
        val maxBudget = totalRamBytes.toDouble() * 0.65
        return when {
            requiredBytes <= comfortableBudget -> RamFitBadge.FITS
            requiredBytes <= maxBudget -> RamFitBadge.TIGHT
            else -> RamFitBadge.TOO_BIG
        }
    }

    // H31: Check basename first, check BF16 before F16, and return "unknown" when unrecognized.
    fun inferQuantizationFromName(fileName: String): String {
        val base = fileName.substringAfterLast('/').substringAfterLast('\\')
        val upper = base.uppercase(Locale.ROOT)
        val quants = listOf(
            "Q4_K_M", "Q4_K_S", "Q5_K_M", "Q5_K_S", "Q6_K", "Q8_0",
            "Q4_0", "IQ4_XS", "BF16", "F16", "CQ2", "CQ4"
        )
        for (q in quants) {
            if (upper.contains(q)) return q
        }
        return if (base.endsWith(".cact", ignoreCase = true)) "CQ2 (Cactus)" else "unknown"
    }

    // H42: Avoid routing unrelated GGUF repos containing "whistle"/"needle" into TASK/SPEECH slots.
    fun inferRoleSlot(fileName: String, repoId: String): ModelRoleSlot {
        val lowerName = fileName.substringAfterLast('/').lowercase(Locale.ROOT)
        val lowerRepo = repoId.lowercase(Locale.ROOT)
        val isCact = lowerName.endsWith(".cact")
        return when {
            (isCact || lowerRepo.contains("cactus")) &&
                (lowerName.contains("whistle") || lowerRepo.contains("whistle")) -> ModelRoleSlot.SPEECH
            isCact || (lowerRepo.contains("cactus") && lowerRepo.contains("needle")) -> ModelRoleSlot.TASK
            else -> ModelRoleSlot.REPLY
        }
    }

    private fun readUpTo(fis: FileInputStream, target: ByteArray): Int {
        var total = 0
        while (total < target.size) {
            val n = fis.read(target, total, target.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    /**
     * H18, H32, H43: Verifies binary magic ("GGUF" or "CACT"), reads header fields safely,
     * handles short reads, distinguishes gemma versions, and never fabricates "cactus-needle"
     * or "llama" metadata for invalid/corrupt files.
     */
    fun inspectModelFile(file: File): GgufHeaderMetadata {
        val quant = inferQuantizationFromName(file.name)
        val isCactExt = file.name.endsWith(".cact", ignoreCase = true)
        if (!file.exists() || file.length() < 24L) {
            return GgufHeaderMetadata(
                isValidGguf = false,
                version = 0,
                tensorCount = 0L,
                kvCount = 0L,
                architecture = if (isCactExt) "unknown-cact" else "unknown",
                contextLength = 4096,
                quantization = quant,
                chatTemplate = if (isCactExt) "cactus-json" else "unknown"
            )
        }

        return try {
            FileInputStream(file).use { fis ->
                val headerBuf = ByteArray(24)
                val read = readUpTo(fis, headerBuf)
                if (read < 24) {
                    return GgufHeaderMetadata(false, 0, 0, 0, "unknown", 4096, quant, "unknown")
                }
                val magic = String(headerBuf, 0, 4, Charsets.US_ASCII)
                if (magic == "CACT") {
                    val bb = ByteBuffer.wrap(headerBuf, 4, 4).order(ByteOrder.LITTLE_ENDIAN)
                    val ver = bb.int.coerceAtLeast(0)
                    return GgufHeaderMetadata(
                        isValidGguf = false,
                        version = ver,
                        tensorCount = 0L,
                        kvCount = 0L,
                        architecture = "cactus-needle",
                        contextLength = 2048,
                        quantization = quant,
                        chatTemplate = "cactus-json"
                    )
                }
                if (magic != "GGUF") {
                    return GgufHeaderMetadata(
                        isValidGguf = false,
                        version = 0,
                        tensorCount = 0L,
                        kvCount = 0L,
                        architecture = "unknown",
                        contextLength = 4096,
                        quantization = quant,
                        chatTemplate = "unknown"
                    )
                }

                val bb = ByteBuffer.wrap(headerBuf, 4, 20).order(ByteOrder.LITTLE_ENDIAN)
                val version = bb.int
                val tensorCount = bb.long
                val kvCount = bb.long
                if (version !in 1..3 || tensorCount < 0L || kvCount < 0L) {
                    return GgufHeaderMetadata(false, version, tensorCount, kvCount, "unknown", 4096, quant, "unknown")
                }

                val previewLen = minOf(65536L, file.length() - 24L).toInt().coerceAtLeast(0)
                val previewBytes = ByteArray(previewLen)
                val previewRead = readUpTo(fis, previewBytes)
                val asciiPreview = String(previewBytes, 0, previewRead, Charsets.ISO_8859_1)

                val archValueRegex = Regex("""general\.architecture[=\x00-\x1f]{1,12}([a-zA-Z0-9_-]{2,20})""")
                val explicitArch = archValueRegex.find(asciiPreview)?.groupValues?.getOrNull(1)?.lowercase(Locale.ROOT)
                val arch = when {
                    explicitArch != null -> explicitArch
                    asciiPreview.contains("gemma3", ignoreCase = true) -> "gemma3"
                    asciiPreview.contains("gemma2", ignoreCase = true) -> "gemma2"
                    asciiPreview.contains("gemma", ignoreCase = true) -> "gemma"
                    asciiPreview.contains("qwen3", ignoreCase = true) -> "qwen3"
                    asciiPreview.contains("qwen2", ignoreCase = true) -> "qwen2"
                    asciiPreview.contains("phi3", ignoreCase = true) -> "phi3"
                    asciiPreview.contains("llama", ignoreCase = true) -> "llama"
                    else -> "unknown"
                }

                val template = when {
                    asciiPreview.contains("<|im_start|>") -> "chatml (<|im_start|>)"
                    asciiPreview.contains("<start_of_turn>") -> "gemma (<start_of_turn>)"
                    asciiPreview.contains("<|start_header_id|>") -> "llama3 (<|start_header_id|>)"
                    else -> "chatml (<|im_start|>)"
                }

                GgufHeaderMetadata(
                    isValidGguf = true,
                    version = version,
                    tensorCount = tensorCount,
                    kvCount = kvCount,
                    architecture = arch,
                    contextLength = if (arch.startsWith("qwen")) 8192 else 4096,
                    quantization = quant,
                    chatTemplate = template
                )
            }
        } catch (_: Throwable) {
            GgufHeaderMetadata(false, 0, 0, 0, "unknown", 4096, quant, "unknown")
        }
    }

    // H34: Check thread interruption while hashing large files.
    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(65536)
            var n = fis.read(buf)
            while (n > 0) {
                if (Thread.currentThread().isInterrupted) {
                    throw InterruptedException("SHA-256 computation cancelled")
                }
                digest.update(buf, 0, n)
                n = fis.read(buf)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    // H33: Dynamically size ByteBuffers so long names/templates never throw BufferOverflowException.
    fun writeValidCactContainer(targetFile: File, modelType: String) {
        targetFile.parentFile?.mkdirs()
        val nameBytes = modelType.toByteArray(Charsets.UTF_8)
        val totalSize = maxOf(512, 4 + 4 + 4 + nameBytes.size + 4 + 4)
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("CACT".toByteArray(Charsets.US_ASCII))
        buf.putInt(3)
        buf.putInt(nameBytes.size)
        buf.put(nameBytes)
        buf.putInt(384)
        buf.putInt(2048)
        FileOutputStream(targetFile).use { fos -> fos.write(buf.array()) }
    }

    fun writeValidGgufContainer(
        targetFile: File,
        arch: String = "llama",
        template: String = "<|im_start|>system\n"
    ) {
        targetFile.parentFile?.mkdirs()
        val payload = "general.architecture=$arch;tokenizer.chat_template=$template"
            .toByteArray(Charsets.UTF_8)
        val totalSize = maxOf(512, 24 + payload.size)
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("GGUF".toByteArray(Charsets.US_ASCII))
        buf.putInt(3)
        buf.putLong(0L)
        buf.putLong(0L)
        buf.put(payload)
        FileOutputStream(targetFile).use { fos -> fos.write(buf.array()) }
    }
}
