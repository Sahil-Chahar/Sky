package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.ChatMessageEntity
import com.example.data.local.InstalledModelEntity
import com.example.data.local.ModelRoleSlot
import com.example.data.local.SkyDatabase
import com.example.data.local.SkyEncryptedPrefs
import com.example.data.local.TaskExecutionLogEntity
import com.example.data.repository.SkyRepository
import com.example.engine.InferenceBroker
import com.example.hub.ModelMetadataInspector
import com.example.tools.ParsedToolCall
import com.example.tools.SkyTaskExecutor
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    private lateinit var context: Context
    private lateinit var db: SkyDatabase
    private lateinit var repository: SkyRepository
    private lateinit var tempModelsDir: File
    private lateinit var localBroker: InferenceBroker
    private lateinit var localExecutor: SkyTaskExecutor

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, SkyDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        tempModelsDir = File(context.cacheDir, "test_models_${System.nanoTime()}").apply { mkdirs() }
        repository = SkyRepository(db.skyDao(), tempModelsDir)
        // C16: Bind broker and executor strictly to the in-memory test DB, never app singleton.
        localBroker = InferenceBroker(
            context = context,
            repository = repository,
            encryptedPrefs = SkyEncryptedPrefs(context),
            modelsDir = tempModelsDir
        )
        localExecutor = SkyTaskExecutor(context, repository)
    }

    @After
    fun tearDown() {
        db.close()
        tempModelsDir.deleteRecursively()
    }

    /**
     * C15: Verifies that Ghost Mode (incognito) writes ZERO rows to `chat_sessions`,
     * `chat_messages`, `embeddings`, `task_execution_logs`, and `memories`.
     */
    @Test
    fun verifyGhostModeWritesZeroDatabaseRows() = runBlocking {
        val ghostSessionId = repository.createOrUpdateSession(
            sessionId = null,
            title = "Secret Ghost Session",
            isGhostMode = true
        )
        assertEquals(-1L, ghostSessionId)

        val ghostMsgId = repository.saveMessage(
            message = ChatMessageEntity(
                sessionId = 1L,
                role = "user",
                content = "Do not persist this message"
            ),
            isGhostMode = true
        )
        assertEquals(-1L, ghostMsgId)

        repository.saveEmbedding(
            sourceType = "MESSAGE",
            sourceId = 1L,
            sessionId = 1L,
            text = "Ghost embedding text",
            vector = FloatArray(384) { 0.5f },
            isGhostMode = true
        )

        val ghostLogId = repository.recordTaskLog(
            log = TaskExecutionLogEntity(
                transcript = "Turn on the flashlight",
                toolName = "flashlight",
                argumentsJson = "{\"state\":\"on\"}",
                riskTier = "tier_1",
                confidence = 0.96f,
                resultSummary = "Flashlight turned ON",
                executionPathUsed = "CameraManager.setTorchMode",
                sttLatencyMs = 45L,
                needleLatencyMs = 38L,
                executionLatencyMs = 8L,
                isReversible = true,
                undoPayloadJson = "{\"previousTorch\":false}"
            ),
            isGhostMode = true
        )
        assertEquals(-1L, ghostLogId)

        assertEquals(0, repository.sessionsFlow.first().size)
        assertEquals(0, repository.getMessagesSnapshot(1L).size)
        assertEquals(0, db.skyDao().getAllEmbeddings().size)
        assertEquals(0, repository.taskLogsFlow.first().size)
        assertEquals(0, repository.memoriesFlow.first().size)
    }

    /**
     * C1: Verifies M0 Native Spike honestly reports `passed == false` when no Reply GGUF is
     * installed, and reports `passed == true` once a valid GGUF container is registered.
     */
    @Test
    fun verifyM0NativeSpikeAndSemanticSearchRoundTrip() = runBlocking {
        localBroker.ensureDefaultModelsBootstrapped()

        // Without any Reply GGUF installed, M0 spike must report honestly (not fake-pass).
        val reportWithoutGguf = localBroker.runM0NativeSpike(roleAssistantHeld = false)
        assertNotNull(reportWithoutGguf)
        assertFalse("Expected M0 spike to stay false without a Reply GGUF", reportWithoutGguf.passed)
        assertEquals("set_timer", reportWithoutGguf.needleToolName)
        assertEquals(384, reportWithoutGguf.embeddingDimension)
        assertTrue(reportWithoutGguf.needleConfidence >= 0.85f)

        // Register a valid test GGUF container and re-verify.
        val testGguf = File(tempModelsDir, "test_smollm2.gguf")
        ModelMetadataInspector.writeValidGgufContainer(testGguf)
        val meta = ModelMetadataInspector.inspectModelFile(testGguf)
        repository.registerInstalledModel(
            InstalledModelEntity(
                modelId = "test/smollm2.gguf",
                repoId = "test/smollm2",
                fileName = testGguf.name,
                displayName = "Test SmolLM2",
                roleSlot = ModelRoleSlot.REPLY.id,
                localFilePath = testGguf.absolutePath,
                sizeBytes = testGguf.length(),
                sha256 = ModelMetadataInspector.computeSha256(testGguf),
                quantization = meta.quantization,
                architecture = meta.architecture,
                contextLength = meta.contextLength,
                chatTemplate = meta.chatTemplate,
                isActiveDefault = true
            ),
            makeDefault = true
        )

        val reportWithGguf = localBroker.runM0NativeSpike(roleAssistantHeld = false)
        assertTrue("Expected M0 Native Spike to pass with valid GGUF: ${reportWithGguf.details}", reportWithGguf.passed)

        // Verify non-ghost session + semantic search via 384-d cosine similarity
        val sessionId = repository.createOrUpdateSession(
            sessionId = null,
            title = "Trip Planning",
            isGhostMode = false
        )
        assertTrue(sessionId > 0L)
        val msgId = repository.saveMessage(
            message = ChatMessageEntity(
                sessionId = sessionId,
                role = "user",
                content = "Pack hiking boots for Yosemite trail"
            ),
            isGhostMode = false
        )
        assertTrue(msgId > 0L)

        val vec = localBroker.computeQueryEmbedding("Pack hiking boots for Yosemite trail")
        repository.saveEmbedding(
            sourceType = "MESSAGE",
            sourceId = msgId,
            sessionId = sessionId,
            text = "Pack hiking boots for Yosemite trail",
            vector = vec,
            isGhostMode = false
        )

        val queryVec = localBroker.computeQueryEmbedding("Pack hiking boots for Yosemite trail")
        val hits = repository.semanticSearch(
            queryVector = queryVec,
            queryText = "Yosemite",
            topK = 5
        )
        assertTrue("Expected semantic search hit", hits.isNotEmpty())
        assertEquals(sessionId, hits.first().sessionId)

        // Verify silent task execution + Undo on reversible tool using in-memory repository
        val outcome = localExecutor.executeToolCall(
            transcript = "Add buy coffee beans to my tasks",
            call = ParsedToolCall(
                toolName = "add_task",
                arguments = mapOf("title" to "Buy coffee beans"),
                argumentsJson = "{\"title\":\"Buy coffee beans\"}",
                confidence = 0.94f,
                matchedTriggerKeyword = true
            ),
            sttLatencyMs = 40L,
            needleLatencyMs = 35L,
            isGhostMode = false
        )
        assertEquals("add_task", outcome.toolName)
        assertTrue(outcome.isReversible)
        assertNotNull(outcome.undoPayloadJson)
    }

    /**
     * C16 + PERF-B2: Verifies persistent Memory CRUD, case-insensitive deduplication,
     * enable/disable toggle, wipeAllData, and Ghost Mode zero-row safety on the in-memory DB.
     */
    @Test
    fun verifyPersistentMemoryCrudAndGhostModeSafety() = runBlocking {
        val id1 = repository.addMemory(content = "Prefers dark mode", category = "preference")
        val dupId = repository.addMemory(content = "  prefers DARK mode ", category = "preference")
        val id2 = repository.addMemory(content = "Dog's name is Milo", category = "person")
        assertTrue(id1 > 0L && id2 > 0L)
        assertEquals("Duplicate memory must return 0L", 0L, dupId)
        assertEquals(2, repository.getMemoriesSnapshot().size)
        assertEquals(2, repository.getEnabledMemoriesSnapshot().size)

        repository.setMemoryEnabled(id1, false)
        assertEquals(1, repository.getEnabledMemoriesSnapshot().size)
        assertEquals("Dog's name is Milo", repository.getEnabledMemoriesSnapshot().first().content)

        repository.updateMemory(id2, "Dog's name is Milo (golden retriever)", "person")
        assertEquals("Dog's name is Milo (golden retriever)", repository.getMemoryById(id2)?.content)

        repository.deleteMemory(id1)
        assertEquals(1, repository.getMemoriesSnapshot().size)

        // Ghost mode remember_fact must NOT persist a memory row into the in-memory DB
        val ghostMemOutcome = localExecutor.executeToolCall(
            transcript = "Remember my secret code is 1234",
            call = ParsedToolCall(
                toolName = "remember_fact",
                arguments = mapOf("content" to "secret code is 1234", "category" to "fact"),
                argumentsJson = "{\"content\":\"secret code is 1234\",\"category\":\"fact\"}",
                confidence = 0.94f,
                matchedTriggerKeyword = true
            ),
            sttLatencyMs = 10L,
            needleLatencyMs = 10L,
            isGhostMode = true
        )
        assertTrue(ghostMemOutcome.spokenSummary.contains("Ghost Mode", ignoreCase = true))
        assertEquals(1, repository.getMemoriesSnapshot().size)

        repository.wipeAllData()
        assertEquals(0, repository.getMemoriesSnapshot().size)
    }
}
