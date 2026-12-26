package com.example.data.repository

import android.util.Log
import com.example.data.local.ChatMessageEntity
import com.example.data.local.ChatSessionEntity
import com.example.data.local.DownloadTaskEntity
import com.example.data.local.EmbeddingEntity
import com.example.data.local.InstalledModelEntity
import com.example.data.local.MemoryEntity
import com.example.data.local.ModelRoleSlot
import com.example.data.local.NoteEntity
import com.example.data.local.SkyDao
import com.example.data.local.TaskExecutionLogEntity
import com.example.data.local.TodoItemEntity
import com.example.data.local.safeTake
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

data class SemanticSearchResult(
    val sessionId: Long?,
    val sourceType: String,
    val sourceId: Long,
    val textPreview: String,
    val score: Float
)

/**
 * Central repository abstracting Room persistence and Ghost Mode privacy rules.
 * When Ghost Mode (`isGhostMode = true`) is active:
 *  - Chat sessions and messages are NOT persisted to Room.
 *  - Semantic embeddings (`EmbeddingEntity`) are NOT stored.
 *  - Task execution logs (`TaskExecutionLogEntity`) are skipped completely.
 */
class SkyRepository(
    private val dao: SkyDao,
    private val modelsDir: File,
    private val onAfterWipeCheckpoint: (suspend () -> Unit)? = null
) {
    val sessionsFlow: Flow<List<ChatSessionEntity>> = dao.observeSessions()
    val todosFlow: Flow<List<TodoItemEntity>> = dao.observeTodos()
    val notesFlow: Flow<List<NoteEntity>> = dao.observeNotes()
    val memoriesFlow: Flow<List<MemoryEntity>> = dao.observeMemories()
    val taskLogsFlow: Flow<List<TaskExecutionLogEntity>> = dao.observeTaskLogs()
    val installedModelsFlow: Flow<List<InstalledModelEntity>> = dao.observeInstalledModels()
    val downloadTasksFlow: Flow<List<DownloadTaskEntity>> = dao.observeDownloadTasks()

    fun observeMessages(sessionId: Long): Flow<List<ChatMessageEntity>> =
        dao.observeMessages(sessionId)

    suspend fun getMessagesSnapshot(sessionId: Long): List<ChatMessageEntity> =
        dao.getMessagesSnapshot(sessionId)

    suspend fun createOrUpdateSession(
        sessionId: Long?,
        title: String,
        isGhostMode: Boolean
    ): Long {
        if (isGhostMode) return -1L
        val now = System.currentTimeMillis()
        if (sessionId != null && sessionId > 0L) {
            val existing = dao.getSessionById(sessionId)
            if (existing != null) {
                dao.touchSession(existing.id, now)
                return existing.id
            }
        }
        return dao.insertSession(
            ChatSessionEntity(
                title = title.trim().safeTake(64).ifBlank { "New Conversation" },
                createdAt = now,
                updatedAt = now
            )
        )
    }

    suspend fun saveMessage(
        message: ChatMessageEntity,
        isGhostMode: Boolean
    ): Long {
        if (isGhostMode || message.sessionId <= 0L) return -1L
        return dao.saveMessageIfSessionExists(message)
    }

    suspend fun updateMessage(message: ChatMessageEntity, isGhostMode: Boolean) {
        if (isGhostMode || message.id <= 0L) return
        dao.updateMessage(message)
    }

    suspend fun deleteMessage(messageId: Long) {
        dao.deleteMessageAndEmbedding(messageId)
    }

    suspend fun renameSession(sessionId: Long, newTitle: String) {
        val cleaned = newTitle.trim().safeTake(64)
        if (cleaned.isBlank()) return
        dao.renameSessionById(sessionId, cleaned)
    }

    suspend fun togglePinSession(sessionId: Long) {
        dao.togglePinSessionById(sessionId)
    }

    suspend fun deleteSession(sessionId: Long) {
        dao.deleteSessionCascade(sessionId)
    }

    // --- Semantic Embeddings (`needle_embed`) ---
    suspend fun saveEmbedding(
        sourceType: String,
        sourceId: Long,
        sessionId: Long?,
        text: String,
        vector: FloatArray,
        isGhostMode: Boolean,
        modelId: String = "needle3.cact",
        modelVersion: Int = 3
    ) {
        if (isGhostMode || sourceId <= 0L || vector.isEmpty()) return
        val entity = EmbeddingEntity.fromFloatArray(
            sourceType = sourceType,
            sourceId = sourceId,
            sessionId = sessionId,
            textPreview = text,
            modelId = modelId,
            modelVersion = modelVersion,
            vector = vector
        )
        dao.upsertEmbeddingIfSourceExists(entity)
    }

    suspend fun semanticSearch(
        queryVector: FloatArray,
        queryText: String,
        topK: Int = 10,
        modelId: String? = null,
        modelVersion: Int? = null
    ): List<SemanticSearchResult> {
        if (topK <= 0) return emptyList()
        val raw = if (queryVector.isNotEmpty()) {
            dao.getEmbeddingsByDimension(queryVector.size)
        } else {
            dao.getAllEmbeddings()
        }
        return withContext(Dispatchers.Default) {
            val lowerQuery = queryText.trim().lowercase(Locale.ROOT)
            val allowKeywordBoost = lowerQuery.length >= 2
            raw.asSequence()
                .filter { emb ->
                    (modelId == null || emb.modelId == modelId) &&
                        (modelVersion == null || emb.modelVersion == modelVersion)
                }
                .map { emb ->
                    val cos = if (queryVector.isNotEmpty()) {
                        EmbeddingEntity.cosineSimilarity(queryVector, emb.toFloatArray())
                    } else {
                        0f
                    }
                    val keywordBoost = if (allowKeywordBoost &&
                        emb.textPreview.lowercase(Locale.ROOT).contains(lowerQuery)
                    ) 0.25f else 0f
                    SemanticSearchResult(
                        sessionId = emb.sessionId,
                        sourceType = emb.sourceType,
                        sourceId = emb.sourceId,
                        textPreview = emb.textPreview,
                        score = (cos + keywordBoost).coerceAtMost(1.0f)
                    )
                }
                .filter { it.score >= 0.18f }
                .sortedByDescending { it.score }
                .take(topK)
                .toList()
        }
    }

    // --- To-Dos & Notes ---
    suspend fun addTodo(title: String, dueNote: String? = null): Long {
        val cleaned = title.trim()
        if (cleaned.isBlank()) return -1L
        return dao.insertTodo(TodoItemEntity(title = cleaned, dueNote = dueNote?.trim()?.takeIf { it.isNotEmpty() }))
    }

    suspend fun getTodosSnapshot(): List<TodoItemEntity> = dao.getTodosSnapshot()

    suspend fun setTodoCompleted(todoId: Long, completed: Boolean) {
        dao.setTodoCompletedById(
            todoId = todoId,
            completed = completed,
            completedAt = if (completed) System.currentTimeMillis() else null
        )
    }

    suspend fun deleteTodo(todoId: Long) {
        dao.deleteTodoById(todoId)
    }

    suspend fun addNote(title: String, body: String): Long {
        val cleanedBody = body.trim()
        val cleanedTitle = title.trim()
        if (cleanedBody.isBlank() && cleanedTitle.isBlank()) return -1L
        return dao.insertNote(
            NoteEntity(
                title = cleanedTitle.ifBlank { cleanedBody.safeTake(36) },
                body = cleanedBody
            )
        )
    }

    suspend fun deleteNote(noteId: Long) {
        dao.deleteNoteAndEmbedding(noteId)
    }

    // --- Persistent Memories ---
    suspend fun getMemoriesSnapshot(): List<MemoryEntity> = dao.getMemoriesSnapshot()

    suspend fun getEnabledMemoriesSnapshot(): List<MemoryEntity> = dao.getEnabledMemoriesSnapshot()

    suspend fun getMemoryById(memoryId: Long): MemoryEntity? = dao.getMemoryById(memoryId)

    suspend fun addMemory(
        content: String,
        category: String = "fact",
        source: String = "manual"
    ): Long {
        val text = content.trim()
        if (text.isBlank()) return -1L
        // PERF-B2: Skip exact case-insensitive duplicates among enabled memories.
        if (dao.getMemoriesSnapshot().any { it.isEnabled && it.content.equals(text, ignoreCase = true) }) {
            return 0L
        }
        val now = System.currentTimeMillis()
        return dao.insertMemory(
            MemoryEntity(
                content = text,
                category = category.trim().ifBlank { "fact" },
                source = source.ifBlank { "manual" },
                isEnabled = true,
                createdAt = now,
                updatedAt = now
            )
        )
    }

    suspend fun updateMemory(memoryId: Long, content: String, category: String) {
        val text = content.trim()
        if (text.isBlank()) return
        dao.updateMemoryAndInvalidateEmbedding(
            memoryId = memoryId,
            content = text,
            category = category.trim(),
            updatedAt = System.currentTimeMillis()
        )
    }

    suspend fun setMemoryEnabled(memoryId: Long, enabled: Boolean) {
        dao.setMemoryEnabledAndSyncEmbedding(
            memoryId = memoryId,
            enabled = enabled,
            updatedAt = System.currentTimeMillis()
        )
    }

    suspend fun deleteMemory(memoryId: Long) {
        dao.deleteMemoryAndEmbedding(memoryId)
    }

    suspend fun clearAllMemories() {
        dao.clearAllMemoriesAndEmbeddings()
    }

    // --- Task Execution Logs (Skipped in Ghost Mode) ---
    suspend fun recordTaskLog(
        log: TaskExecutionLogEntity,
        isGhostMode: Boolean
    ): Long {
        if (isGhostMode) return -1L
        return dao.insertTaskLog(log)
    }

    suspend fun getTaskLogById(logId: Long): TaskExecutionLogEntity? =
        dao.getTaskLogById(logId)

    suspend fun tryClaimTaskLogUndo(logId: Long): Boolean =
        dao.tryClaimTaskLogUndo(logId) > 0

    suspend fun releaseTaskLogUndoClaim(logId: Long) {
        dao.releaseTaskLogUndoClaim(logId)
    }

    suspend fun markTaskLogUndone(logId: Long) {
        dao.tryClaimTaskLogUndo(logId)
    }

    // --- Models & Downloads ---
    suspend fun getInstalledModelsSnapshot(): List<InstalledModelEntity> =
        dao.getInstalledModelsSnapshot()

    suspend fun getActiveModelForRole(slot: ModelRoleSlot): InstalledModelEntity? =
        dao.getActiveModelForRole(slot.id)

    suspend fun registerInstalledModel(model: InstalledModelEntity, makeDefault: Boolean = true) {
        dao.registerInstalledModelTx(model, makeDefault)
    }

    suspend fun setDefaultModelForRole(modelId: String, slot: ModelRoleSlot): Boolean =
        dao.setDefaultModelForRoleTx(modelId, slot.id)

    private fun isInsideModelsDir(file: File): Boolean = try {
        val base = modelsDir.canonicalFile
        val target = file.canonicalFile
        target.path.startsWith(base.path + File.separator) || target == base
    } catch (_: Throwable) {
        false
    }

    suspend fun deleteInstalledModel(model: InstalledModelEntity) {
        withContext(Dispatchers.IO) {
            try {
                val f = File(model.localFilePath)
                // D14: Ensure deletion path stays strictly inside modelsDir.
                if (isInsideModelsDir(f) && f.canonicalFile != modelsDir.canonicalFile && f.exists() && !f.delete()) {
                    Log.w(TAG, "Failed deleting model file: ${f.name}")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Exception deleting model file: ${t.javaClass.simpleName}")
            }
        }
        dao.deleteInstalledModelAndPromoteFallback(model)
    }

    suspend fun upsertDownloadTask(task: DownloadTaskEntity) {
        dao.upsertDownloadTask(task)
    }

    suspend fun getDownloadTask(taskId: String): DownloadTaskEntity? =
        dao.getDownloadTask(taskId)

    suspend fun deleteDownloadTask(taskId: String) {
        dao.deleteDownloadTask(taskId)
    }

    suspend fun wipeAllData() {
        dao.wipeAllTables()
        withContext(Dispatchers.IO) {
            onAfterWipeCheckpoint?.invoke()
            try {
                modelsDir.listFiles()?.forEach { child ->
                    if (isInsideModelsDir(child) && !child.deleteRecursively()) {
                        Log.w(TAG, "Failed deleting during wipe: ${child.name}")
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Exception wiping modelsDir: ${t.javaClass.simpleName}")
            }
        }
    }

    companion object {
        private const val TAG = "SkyRepository"
    }
}
