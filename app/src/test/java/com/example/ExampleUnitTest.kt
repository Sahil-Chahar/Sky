package com.example

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import com.example.data.local.ChatMessageEntity
import com.example.data.local.ToolRiskTier
import com.example.engine.ChunkedEmbeddingQueue
import com.example.engine.EmbeddingJob
import com.example.engine.LlamaNativeBridge
import com.example.hub.HuggingFaceHubClient
import com.example.hub.ModelDownloadManager
import com.example.tools.ParsedToolCall
import com.example.tools.RouteAction
import com.example.tools.SkyToolCatalog
import com.example.ui.theme.SkyThemePalettes
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleUnitTest {

    /**
     * 1. WCAG 2.1 Contrast Token Verification Test (C17):
     * Verifies flat tokens, NeuSurface accentFill gradient stops (+/- 6%), inset TL surface,
     * M3 surfaceVariant/onSurfaceVariant, status fills/on*, and user-bubble inline code tint.
     */
    @Test
    fun verifyWcagContrastRatiosAcrossAllThemePalettes() {
        for (spec in SkyThemePalettes.AllSpecs) {
            val tag = "${spec.preset.displayName}-${if (spec.isDark) "Dark" else "Light"}"

            assertTrue("$tag primaryText on bg", SkyThemePalettes.wcagContrastRatio(spec.primaryText, spec.bg) >= 4.5)
            assertTrue("$tag mutedText on bg", SkyThemePalettes.wcagContrastRatio(spec.mutedText, spec.bg) >= 4.5)
            assertTrue("$tag accentText on bg", SkyThemePalettes.wcagContrastRatio(spec.accentText, spec.bg) >= 4.5)
            assertTrue("$tag onAccentText on accentFill", SkyThemePalettes.wcagContrastRatio(spec.onAccentText, spec.accentFill) >= 4.5)
            assertTrue("$tag successText on bg", SkyThemePalettes.wcagContrastRatio(spec.successText, spec.bg) >= 4.5)
            assertTrue("$tag warningText on bg", SkyThemePalettes.wcagContrastRatio(spec.warningText, spec.bg) >= 4.5)
            assertTrue("$tag errorText on bg", SkyThemePalettes.wcagContrastRatio(spec.errorText, spec.bg) >= 4.5)
            assertTrue("$tag accent UI on bg", SkyThemePalettes.wcagContrastRatio(spec.accent, spec.bg) >= 3.0)

            // NeuSurface accentFill gradient stops (+/- 6%)
            val accentTl = lerp(spec.accentFill, spec.hi, 0.06f)
            val accentBr = lerp(spec.accentFill, spec.lo, 0.06f)
            assertTrue("$tag onAccent on accentTl", SkyThemePalettes.wcagContrastRatio(spec.onAccentText, accentTl) >= 4.5)
            assertTrue("$tag onAccent on accentBr", SkyThemePalettes.wcagContrastRatio(spec.onAccentText, accentBr) >= 4.5)

            // Inset TL gradient surface used in NeuSurface(depth = -1)
            val insetTl = lerp(spec.bg, spec.lo, if (spec.isDark) 0.35f else 0.25f)
            assertTrue("$tag mutedText on insetTl", SkyThemePalettes.wcagContrastRatio(spec.mutedText, insetTl) >= 4.5)
            assertTrue("$tag accentText on insetTl", SkyThemePalettes.wcagContrastRatio(spec.accentText, insetTl) >= 4.5)

            // M3 surfaceVariant & status fill pairs
            val surfaceVariant = lerp(spec.bg, spec.lo, 0.25f)
            assertTrue("$tag mutedText on surfaceVariant", SkyThemePalettes.wcagContrastRatio(spec.mutedText, surfaceVariant) >= 4.5)
            assertTrue("$tag onSuccessFill on successFill", SkyThemePalettes.wcagContrastRatio(spec.onSuccessFill, spec.successFill) >= 4.5)
            assertTrue("$tag onWarningFill on warningFill", SkyThemePalettes.wcagContrastRatio(spec.onWarningFill, spec.warningFill) >= 4.5)
            assertTrue("$tag onErrorFill on errorFill", SkyThemePalettes.wcagContrastRatio(spec.onErrorFill, spec.errorFill) >= 4.5)

            // User-bubble inline code overlay color composited over accentFill (U19)
            val overlay = if (spec.isDark) Color.White.copy(alpha = 0.24f) else Color.Black.copy(alpha = 0.20f)
            val compositedCodeBg = Color(
                red = overlay.red * overlay.alpha + spec.accentFill.red * (1f - overlay.alpha),
                green = overlay.green * overlay.alpha + spec.accentFill.green * (1f - overlay.alpha),
                blue = overlay.blue * overlay.alpha + spec.accentFill.blue * (1f - overlay.alpha),
                alpha = 1f
            )
            assertTrue("$tag inline code on user bubble", SkyThemePalettes.wcagContrastRatio(spec.onAccentText, compositedCodeBg) >= 4.5)
        }
    }

    /**
     * 2. Risk-Tier Routing, NaN Confidence Rejection (T5), Screen Context Gate, and all 24 Tools (C32).
     */
    @Test
    fun verifyRiskTierRoutingAndReversibilityFlags() {
        val highConfidenceSms = ParsedToolCall(
            toolName = "send_sms",
            arguments = mapOf("recipient" to "Mom", "message" to "Hello"),
            argumentsJson = "{\"recipient\":\"Mom\",\"message\":\"Hello\"}",
            confidence = 0.99f,
            matchedTriggerKeyword = true
        )
        val screenRoute = SkyToolCatalog.evaluateToolRouteDecision(
            candidateCall = highConfidenceSms,
            isScreenContextQuery = true,
            isDeviceLocked = false
        )
        assertTrue(screenRoute is RouteAction.RouteToReplyModel)
        assertTrue((screenRoute as RouteAction.RouteToReplyModel).toolsDisabledForScreenContext)

        // T5: NaN confidence must never execute tools.
        val nanRoute = SkyToolCatalog.evaluateToolRouteDecision(
            candidateCall = highConfidenceSms.copy(confidence = Float.NaN),
            isScreenContextQuery = false,
            isDeviceLocked = false
        )
        assertTrue(nanRoute is RouteAction.RouteToReplyModel)

        val flashlightCall = ParsedToolCall(
            toolName = "flashlight",
            arguments = mapOf("state" to "on"),
            argumentsJson = "{\"state\":\"on\"}",
            confidence = 0.72f,
            matchedTriggerKeyword = false
        )
        assertTrue(
            SkyToolCatalog.evaluateToolRouteDecision(flashlightCall, false, false) is RouteAction.ExecuteImmediately
        )

        val timerTriggerCall = ParsedToolCall(
            toolName = "set_timer",
            arguments = mapOf("seconds" to "300"),
            argumentsJson = "{\"seconds\":300}",
            confidence = 0.52f,
            matchedTriggerKeyword = true
        )
        assertTrue(
            SkyToolCatalog.evaluateToolRouteDecision(timerTriggerCall, false, false) is RouteAction.ExecuteImmediately
        )
        assertTrue(
            SkyToolCatalog.evaluateToolRouteDecision(timerTriggerCall.copy(confidence = 0.40f), false, false) is RouteAction.RouteToReplyModel
        )
        assertTrue(
            SkyToolCatalog.evaluateToolRouteDecision(highConfidenceSms.copy(confidence = 0.80f), false, false) is RouteAction.RouteToReplyModel
        )
        val smsCountdown = SkyToolCatalog.evaluateToolRouteDecision(highConfidenceSms, false, false)
        assertTrue(smsCountdown is RouteAction.StartTier2Countdown)
        assertEquals(3, (smsCountdown as RouteAction.StartTier2Countdown).countdownSeconds)

        assertTrue(
            SkyToolCatalog.evaluateToolRouteDecision(highConfidenceSms, false, isDeviceLocked = true) is RouteAction.RequireUnlockForTier2
        )
        assertTrue(
            SkyToolCatalog.evaluateToolRouteDecision(
                highConfidenceSms,
                isScreenContextQuery = false,
                isDeviceLocked = false,
                instantTier2Tools = setOf("send_sms")
            ) is RouteAction.ExecuteImmediately
        )

        // C32: Cover all 24 built-in tools explicitly.
        assertEquals(24, SkyToolCatalog.BuiltInTools.size)
        val nonReversibleTools = listOf(
            "set_alarm", "set_timer", "open_app", "navigate_to", "web_search",
            "wifi_toggle", "bluetooth_toggle", "media_control", "list_tasks",
            "battery_status", "current_time", "recall_memory", "send_sms", "place_call"
        )
        for (name in nonReversibleTools) {
            val tool = SkyToolCatalog.byName(name)
            assertNotNull("Expected tool $name", tool)
            assertFalse("Tool $name must NOT claim Undo reversibility", tool!!.isReversible)
        }

        val reversibleTools = listOf(
            "flashlight", "volume", "brightness", "do_not_disturb",
            "add_task", "complete_task", "take_note", "create_calendar_event",
            "remember_fact", "forget_memory"
        )
        for (name in reversibleTools) {
            val tool = SkyToolCatalog.byName(name)
            assertNotNull("Expected tool $name", tool)
            assertTrue("Tool $name must support Undo reversibility", tool!!.isReversible)
        }

        assertEquals(ToolRiskTier.TIER_2, SkyToolCatalog.byName("send_sms")?.riskTier)
        assertEquals(ToolRiskTier.TIER_2, SkyToolCatalog.byName("place_call")?.riskTier)
    }

    /**
     * 3. Chunked Non-Preemptible `needle_embed` Queue Gating Test (C32: latch instead of sleep).
     */
    @Test
    fun verifyChunkedEmbeddingQueueDefersWhileVoiceSessionActive() {
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val latch = CountDownLatch(3)

        val queue = ChunkedEmbeddingQueue(
            singleThreadDispatcher = dispatcher,
            embedFn = { FloatArray(384) { 0.1f } },
            onPersistEmbedding = { _, _ ->
                latch.countDown()
            }
        )

        queue.setVoiceSessionActive(true)
        queue.enqueue(EmbeddingJob("MESSAGE", 1L, 10L, "First message to embed", isGhostMode = false))
        queue.enqueue(EmbeddingJob("MESSAGE", 2L, 10L, "Second message to embed", isGhostMode = false))
        queue.enqueue(EmbeddingJob("NOTE", 3L, null, "Third note to embed", isGhostMode = false))
        queue.enqueue(EmbeddingJob("MESSAGE", 4L, 10L, "Private ghost message", isGhostMode = true))

        // Overlapping activate/deactivate must stay refcounted (I5).
        queue.setVoiceSessionActive(true)
        queue.setVoiceSessionActive(false)
        assertFalse("Latch must not complete while voice session refcount > 0", latch.await(100, TimeUnit.MILLISECONDS))
        assertEquals(0, queue.startedJobsDuringActiveVoiceSession.get())
        assertEquals(0, queue.completedJobsCount.get())
        assertEquals(3, queue.pendingCount())

        queue.setVoiceSessionActive(false)
        val completedInTime = latch.await(3, TimeUnit.SECONDS)
        assertTrue("Expected all 3 queued embedding jobs to persist after voice session ended", completedInTime)
        val countDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (queue.completedJobsCount.get() < 3 && System.nanoTime() < countDeadline) {
            Thread.sleep(5L)
        }
        assertEquals(0, queue.startedJobsDuringActiveVoiceSession.get())
        assertEquals(3, queue.completedJobsCount.get())
        assertEquals(0, queue.pendingCount())

        queue.shutdown()
        executor.shutdownNow()
    }

    /**
     * 4. Hugging Face Hub Parsing, SHA-256 validation (H9), parseOwnerRepo (H1), and Resume Offset (H39).
     */
    @Test
    fun verifyHuggingFaceHubParsingAndResumeOffset() {
        val hubClient = HuggingFaceHubClient()
        val validSha = "a".repeat(64)

        val sampleModelsJson = """
            [
              {"id": "HuggingFaceTB/SmolLM2-360M-Instruct-GGUF", "downloads": 185000, "likes": 920, "gated": false},
              {"id": "meta-llama/Llama-3.2-1B-Instruct", "downloads": 500000, "likes": 2100, "gated": "auto"}
            ]
        """.trimIndent()

        val parsedModels = hubClient.parseModelsJsonArray(sampleModelsJson, isTaskSpeechTab = false)
        assertEquals(2, parsedModels.size)
        assertFalse(parsedModels[0].isGated)
        assertTrue(parsedModels[1].isGated)

        val sampleTreeJson = """
            [
              {"type": "file", "path": "README.md", "size": 1200},
              {"type": "file", "path": "smollm2-360m-instruct-q8_0.gguf", "size": 386400000, "lfs": {"size": 386400000, "oid": "$validSha"}},
              {"type": "file", "path": "bad-sha-q4_k_m.gguf", "size": 1000000, "lfs": {"size": 1000000, "oid": "abc123sha256"}},
              {"type": "file", "path": "model-00001-of-00002.gguf", "size": 2000000000}
            ]
        """.trimIndent()

        val parsedFiles = hubClient.parseRepoTreeJson("HuggingFaceTB/SmolLM2-360M-Instruct-GGUF", sampleTreeJson)
        // Split shards excluded (H19); invalid short OID normalized to null (H9).
        assertEquals(2, parsedFiles.size)
        val q8 = parsedFiles.first { it.fileName.contains("q8_0") }
        val badSha = parsedFiles.first { it.fileName.contains("bad-sha") }
        assertEquals("Q8_0", q8.quantization)
        assertEquals(validSha, q8.sha256)
        assertNull(badSha.sha256)

        // parseOwnerRepo strict validation (H1/H26)
        assertEquals("owner/repo", HuggingFaceHubClient.parseOwnerRepo("owner/repo"))
        assertEquals("owner/repo", HuggingFaceHubClient.parseOwnerRepo("https://huggingface.co/owner/repo/tree/main"))
        assertEquals("owner/repo", HuggingFaceHubClient.parseOwnerRepo("https://hf.co/owner/repo"))
        assertNull(HuggingFaceHubClient.parseOwnerRepo("../evil/repo"))
        assertNull(HuggingFaceHubClient.parseOwnerRepo("https://evil.example/owner/repo"))
        assertNull(HuggingFaceHubClient.parseOwnerRepo("owner/repo?foo=bar"))

        // H39: Returning 0L when existing >= total restarts safely instead of causing HTTP 416.
        assertEquals(0L, ModelDownloadManager.computeResumeByteOffset(0L, 1000L))
        assertEquals(0L, ModelDownloadManager.computeResumeByteOffset(-50L, 1000L))
        assertEquals(450L, ModelDownloadManager.computeResumeByteOffset(450L, 1000L))
        assertEquals(0L, ModelDownloadManager.computeResumeByteOffset(1000L, 1000L))
        assertEquals(0L, ModelDownloadManager.computeResumeByteOffset(1200L, 1000L))

        val multiQuantTreeJson = """
            [
              {"type": "file", "path": "mmproj-model-f16.gguf", "size": 500000000},
              {"type": "file", "path": "imatrix.gguf", "size": 120000},
              {"type": "file", "path": "qwen-model-F16.gguf", "size": 3000000000},
              {"type": "file", "path": "qwen-model-Q8_0.gguf", "size": 1600000000},
              {"type": "file", "path": "qwen-model-Q4_K_M.gguf", "size": 900000000}
            ]
        """.trimIndent()
        val sortedFiles = hubClient.parseRepoTreeJson("Qwen/Qwen2.5-1.5B-GGUF", multiQuantTreeJson)
        assertEquals(3, sortedFiles.size)
        assertEquals("qwen-model-Q4_K_M.gguf", sortedFiles[0].fileName)
        assertEquals("qwen-model-Q8_0.gguf", sortedFiles[1].fileName)
        assertEquals("qwen-model-F16.gguf", sortedFiles[2].fileName)
    }

    /**
     * 5. Natural Call/SMS/Memory Extraction, splitThinkBlocks (E2), and buildMessages (PERF-B1).
     */
    @Test
    fun verifyNaturalCallSmsMemoryExtractionAndPromptInjection() {
        val bridge = com.example.engine.CactusNativeBridge

        val callMom = bridge.completeToolCall("Call my mom please").parsedCall
        assertNotNull(callMom)
        assertEquals("place_call", callMom?.toolName)
        assertEquals("mom", callMom?.arguments?.get("recipient")?.lowercase())

        val makeCall = bridge.completeToolCall("Make a call to John Doe").parsedCall
        assertNotNull(makeCall)
        assertEquals("place_call", makeCall?.toolName)
        assertEquals("John Doe", makeCall?.arguments?.get("recipient"))

        val ringAlex = bridge.completeToolCall("Ring Alex.").parsedCall
        assertNotNull(ringAlex)
        assertEquals("place_call", ringAlex?.toolName)
        assertEquals("Alex", ringAlex?.arguments?.get("recipient"))

        val smsMulti = bridge.completeToolCall("Text John Doe saying hello there").parsedCall
        assertNotNull(smsMulti)
        assertEquals("send_sms", smsMulti?.toolName)
        assertEquals("John Doe", smsMulti?.arguments?.get("recipient"))
        assertEquals("hello there", smsMulti?.arguments?.get("message"))

        val remember = bridge.completeToolCall("Remember that I prefer concise answers").parsedCall
        assertNotNull(remember)
        assertEquals("remember_fact", remember?.toolName)
        assertEquals("preference", remember?.arguments?.get("category"))
        assertTrue(remember?.arguments?.get("content")?.contains("concise") == true)

        val recall = bridge.completeToolCall("What do you remember about me?").parsedCall
        assertNotNull(recall)
        assertEquals("recall_memory", recall?.toolName)

        val forget = bridge.completeToolCall("Forget concise answers.").parsedCall
        assertNotNull(forget)
        assertEquals("forget_memory", forget?.toolName)
        assertEquals("concise answers", forget?.arguments?.get("query"))

        // E2: Multiple <think> blocks must all be extracted cleanly.
        val (visible, think) = LlamaNativeBridge.splitThinkBlocks("<think>step 1</think>Hello <think>step 2</think>World")
        assertEquals("Hello World", visible.trim())
        assertTrue(think?.contains("step 1") == true && think.contains("step 2"))

        // PERF-B1: tool role maps to assistant, and failed user+error pairs are dropped from history.
        val history = listOf(
            ChatMessageEntity(id = 1L, sessionId = 1L, role = "user", content = "bad turn"),
            ChatMessageEntity(id = 2L, sessionId = 1L, role = "assistant", content = "${LlamaNativeBridge.ERROR_PREFIX} model missing"),
            ChatMessageEntity(id = 3L, sessionId = 1L, role = "user", content = "flash"),
            ChatMessageEntity(id = 4L, sessionId = 1L, role = "tool", content = "Flashlight turned ON")
        )
        val (rolesWithMem, contentsWithMem) = LlamaNativeBridge.buildMessages(
            systemPrompt = "You are Sky.",
            history = history,
            userPrompt = "Hi",
            screenContextSnippet = null,
            memories = listOf("User prefers metric units", "Lives in Bengaluru")
        )
        assertEquals("system", rolesWithMem[0])
        assertTrue(contentsWithMem[0].contains("[SAVED USER MEMORIES]:"))
        assertTrue(contentsWithMem[0].contains("User prefers metric units"))
        assertFalse(contentsWithMem.any { it.contains("bad turn") })
        assertFalse(contentsWithMem.any { it.contains("model missing") })
        assertTrue(rolesWithMem.contains("assistant"))
        assertFalse(rolesWithMem.contains("tool"))

        val (_, contentsWithoutMem) = LlamaNativeBridge.buildMessages(
            systemPrompt = "You are Sky.",
            history = emptyList(),
            userPrompt = "Hi",
            screenContextSnippet = null,
            memories = emptyList()
        )
        assertFalse(contentsWithoutMem[0].contains("[SAVED USER MEMORIES]:"))
    }
}
