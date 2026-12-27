package com.example.data.local

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Dao
interface SkyDao {

    // --- Chat Sessions & Messages ---
    @Query("SELECT * FROM chat_sessions ORDER BY isPinned DESC, updatedAt DESC, id DESC")
    fun observeSessions(): Flow<List<ChatSessionEntity>>

    @Query(
        "SELECT * FROM chat_sessions WHERE title LIKE '%' || :escapedQuery || '%' ESCAPE '\\' " +
            "ORDER BY isPinned DESC, updatedAt DESC, id DESC"
    )
    suspend fun searchSessionsByKeyword(escapedQuery: String): List<ChatSessionEntity>

    @Query("SELECT * FROM chat_sessions WHERE id = :sessionId LIMIT 1")
    suspend fun getSessionById(sessionId: Long): ChatSessionEntity?

    @Query("UPDATE chat_sessions SET updatedAt = :updatedAt WHERE id = :sessionId")
    suspend fun touchSession(sessionId: Long, updatedAt: Long)

    @Query("UPDATE chat_sessions SET title = :title WHERE id = :sessionId")
    suspend fun renameSessionById(sessionId: Long, title: String)

    @Query("UPDATE chat_sessions SET isPinned = NOT isPinned WHERE id = :sessionId")
    suspend fun togglePinSessionById(sessionId: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSession(session: ChatSessionEntity): Long

    @Update
    suspend fun updateSession(session: ChatSessionEntity)

    @Query("DELETE FROM chat_sessions WHERE id = :sessionId")
    suspend fun deleteSession(sessionId: Long)

    @Query("DELETE FROM chat_messages WHERE sessionId = :sessionId")
    suspend fun deleteMessagesForSession(sessionId: Long)

    @Query("SELECT * FROM chat_messages WHERE sessionId = :sessionId ORDER BY timestamp ASC, id ASC")
    fun observeMessages(sessionId: Long): Flow<List<ChatMessageEntity>>

    @Query("SELECT * FROM chat_messages WHERE sessionId = :sessionId ORDER BY timestamp ASC, id ASC")
    suspend fun getMessagesSnapshot(sessionId: Long): List<ChatMessageEntity>

    @Query("SELECT id FROM chat_messages WHERE id = :messageId LIMIT 1")
    suspend fun getMessageIdIfExists(messageId: Long): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: ChatMessageEntity): Long

    @Update
    suspend fun updateMessage(message: ChatMessageEntity)

    @Query("DELETE FROM chat_messages WHERE id = :messageId")
    suspend fun deleteMessageById(messageId: Long)

    @Transaction
    suspend fun saveMessageIfSessionExists(message: ChatMessageEntity): Long {
        if (getSessionById(message.sessionId) == null) return -1L
        val id = insertMessage(message)
        touchSession(message.sessionId, System.currentTimeMillis())
        return id
    }

    @Transaction
    suspend fun deleteMessageAndEmbedding(messageId: Long) {
        deleteMessageById(messageId)
        deleteEmbeddingForSource("MESSAGE", messageId)
    }

    @Transaction
    suspend fun deleteSessionCascade(sessionId: Long) {
        deleteMessagesForSession(sessionId)
        deleteEmbeddingsForSession(sessionId)
        deleteSession(sessionId)
    }

    // --- Separate Embeddings Table (needle_embed) ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEmbedding(embedding: EmbeddingEntity): Long

    @Query("SELECT * FROM embeddings ORDER BY createdAt DESC, id DESC LIMIT 5000")
    suspend fun getAllEmbeddings(): List<EmbeddingEntity>

    @Query(
        "SELECT * FROM embeddings WHERE dimension = :dimension " +
            "ORDER BY createdAt DESC, id DESC LIMIT 5000"
    )
    suspend fun getEmbeddingsByDimension(dimension: Int): List<EmbeddingEntity>

    @Query("DELETE FROM embeddings WHERE sourceType = :sourceType AND sourceId = :sourceId")
    suspend fun deleteEmbeddingForSource(sourceType: String, sourceId: Long)

    @Query("DELETE FROM embeddings WHERE sessionId = :sessionId")
    suspend fun deleteEmbeddingsForSession(sessionId: Long)

    @Transaction
    suspend fun upsertEmbeddingIfSourceExists(embedding: EmbeddingEntity): Boolean {
        val exists = when (embedding.sourceType) {
            "MESSAGE" -> getMessageIdIfExists(embedding.sourceId) != null
            "NOTE" -> getNoteById(embedding.sourceId) != null
            "MEMORY" -> getMemoryById(embedding.sourceId)?.isEnabled == true
            else -> true
        }
        if (!exists) return false
        upsertEmbedding(embedding)
        return true
    }

    // --- To-Do List ---
    @Query("SELECT * FROM todo_items ORDER BY isCompleted ASC, createdAt DESC, id DESC")
    fun observeTodos(): Flow<List<TodoItemEntity>>

    @Query("SELECT * FROM todo_items ORDER BY isCompleted ASC, createdAt DESC, id DESC")
    suspend fun getTodosSnapshot(): List<TodoItemEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTodo(todo: TodoItemEntity): Long

    @Update
    suspend fun updateTodo(todo: TodoItemEntity)

    @Query("UPDATE todo_items SET isCompleted = :completed, completedAt = :completedAt WHERE id = :todoId")
    suspend fun setTodoCompletedById(todoId: Long, completed: Boolean, completedAt: Long?)

    @Query("DELETE FROM todo_items WHERE id = :todoId")
    suspend fun deleteTodoById(todoId: Long)

    // --- Notes ---
    @Query("SELECT * FROM notes ORDER BY createdAt DESC, id DESC")
    fun observeNotes(): Flow<List<NoteEntity>>

    @Query("SELECT * FROM notes ORDER BY createdAt DESC, id DESC")
    suspend fun getNotesSnapshot(): List<NoteEntity>

    @Query("SELECT * FROM notes WHERE id = :noteId LIMIT 1")
    suspend fun getNoteById(noteId: Long): NoteEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertNote(note: NoteEntity): Long

    @Query("DELETE FROM notes WHERE id = :noteId")
    suspend fun deleteNoteById(noteId: Long)

    @Transaction
    suspend fun deleteNoteAndEmbedding(noteId: Long) {
        deleteNoteById(noteId)
        deleteEmbeddingForSource("NOTE", noteId)
    }

    // --- Persistent Memories ---
    @Query("SELECT * FROM memories ORDER BY isEnabled DESC, updatedAt DESC, id DESC")
    fun observeMemories(): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memories ORDER BY isEnabled DESC, updatedAt DESC, id DESC")
    suspend fun getMemoriesSnapshot(): List<MemoryEntity>

    @Query("SELECT * FROM memories WHERE isEnabled = 1 ORDER BY updatedAt DESC, id DESC LIMIT 40")
    suspend fun getEnabledMemoriesSnapshot(): List<MemoryEntity>

    @Query("SELECT * FROM memories WHERE id = :memoryId LIMIT 1")
    suspend fun getMemoryById(memoryId: Long): MemoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMemory(memory: MemoryEntity): Long

    @Transaction
    suspend fun insertMemoryIfNotDuplicate(memory: MemoryEntity): Long {
        if (getMemoriesSnapshot().any { it.isEnabled && it.content.equals(memory.content, ignoreCase = true) }) {
            return 0L
        }
        return insertMemory(memory)
    }

    @Update
    suspend fun updateMemory(memory: MemoryEntity)

    @Query("UPDATE memories SET content = :content, category = :category, updatedAt = :updatedAt WHERE id = :memoryId")
    suspend fun updateMemoryFields(memoryId: Long, content: String, category: String, updatedAt: Long)

    @Query("UPDATE memories SET isEnabled = :enabled, updatedAt = :updatedAt WHERE id = :memoryId")
    suspend fun setMemoryEnabledField(memoryId: Long, enabled: Boolean, updatedAt: Long)

    @Query("DELETE FROM memories WHERE id = :memoryId")
    suspend fun deleteMemoryById(memoryId: Long)

    @Query("DELETE FROM memories")
    suspend fun wipeAllMemories()

    @Query("DELETE FROM embeddings WHERE sourceType = 'MEMORY'")
    suspend fun deleteAllMemoryEmbeddings()

    @Transaction
    suspend fun updateMemoryAndInvalidateEmbedding(memoryId: Long, content: String, category: String, updatedAt: Long) {
        val existing = getMemoryById(memoryId) ?: return
        val cat = category.ifBlank { existing.category }
        updateMemoryFields(memoryId, content, cat, updatedAt)
        deleteEmbeddingForSource("MEMORY", memoryId)
    }

    @Transaction
    suspend fun setMemoryEnabledAndSyncEmbedding(memoryId: Long, enabled: Boolean, updatedAt: Long) {
        setMemoryEnabledField(memoryId, enabled, updatedAt)
        if (!enabled) {
            deleteEmbeddingForSource("MEMORY", memoryId)
        }
    }

    @Transaction
    suspend fun deleteMemoryAndEmbedding(memoryId: Long) {
        deleteMemoryById(memoryId)
        deleteEmbeddingForSource("MEMORY", memoryId)
    }

    @Transaction
    suspend fun clearAllMemoriesAndEmbeddings() {
        wipeAllMemories()
        deleteAllMemoryEmbeddings()
    }

    // --- Task Execution History Logs ---
    @Query("SELECT * FROM task_execution_logs ORDER BY timestamp DESC, id DESC LIMIT 200")
    fun observeTaskLogs(): Flow<List<TaskExecutionLogEntity>>

    @Query("SELECT * FROM task_execution_logs WHERE id = :logId LIMIT 1")
    suspend fun getTaskLogById(logId: Long): TaskExecutionLogEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTaskLog(log: TaskExecutionLogEntity): Long

    @Update
    suspend fun updateTaskLog(log: TaskExecutionLogEntity)

    @Query("UPDATE task_execution_logs SET isUndone = 1 WHERE id = :logId AND isUndone = 0")
    suspend fun tryClaimTaskLogUndo(logId: Long): Int

    @Query("UPDATE task_execution_logs SET isUndone = 0 WHERE id = :logId")
    suspend fun releaseTaskLogUndoClaim(logId: Long)

    @Query("DELETE FROM task_execution_logs")
    suspend fun clearTaskLogs()

    // --- Installed Models & Active Slots ---
    @Query("SELECT * FROM installed_models ORDER BY installedAt DESC, modelId ASC")
    fun observeInstalledModels(): Flow<List<InstalledModelEntity>>

    @Query("SELECT * FROM installed_models ORDER BY installedAt DESC, modelId ASC")
    suspend fun getInstalledModelsSnapshot(): List<InstalledModelEntity>

    @Query("SELECT * FROM installed_models WHERE modelId = :modelId LIMIT 1")
    suspend fun getInstalledModelById(modelId: String): InstalledModelEntity?

    @Query("SELECT * FROM installed_models WHERE roleSlot = :roleSlot AND isActiveDefault = 1 LIMIT 1")
    suspend fun getActiveModelForRole(roleSlot: String): InstalledModelEntity?

    @Query("SELECT * FROM installed_models WHERE roleSlot = :roleSlot ORDER BY installedAt DESC, modelId ASC LIMIT 1")
    suspend fun getLatestModelForRole(roleSlot: String): InstalledModelEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertInstalledModel(model: InstalledModelEntity)

    @Query("UPDATE installed_models SET isActiveDefault = 0 WHERE roleSlot = :roleSlot")
    suspend fun clearActiveDefaultForRole(roleSlot: String)

    @Query("UPDATE installed_models SET isActiveDefault = 1 WHERE modelId = :modelId AND roleSlot = :roleSlot")
    suspend fun setActiveDefaultModel(modelId: String, roleSlot: String): Int

    @Query("DELETE FROM installed_models WHERE modelId = :modelId")
    suspend fun deleteInstalledModel(modelId: String)

    @Transaction
    suspend fun registerInstalledModelTx(model: InstalledModelEntity, makeDefault: Boolean) {
        val existing = getInstalledModelById(model.modelId)
        val shouldBeDefault = makeDefault || (existing?.isActiveDefault == true && existing.roleSlot == model.roleSlot)
        if (shouldBeDefault) {
            clearActiveDefaultForRole(model.roleSlot)
        }
        upsertInstalledModel(model.copy(isActiveDefault = shouldBeDefault))
    }

    @Transaction
    suspend fun setDefaultModelForRoleTx(modelId: String, roleSlot: String): Boolean {
        val existing = getInstalledModelById(modelId) ?: return false
        if (existing.roleSlot != roleSlot) return false
        clearActiveDefaultForRole(roleSlot)
        return setActiveDefaultModel(modelId, roleSlot) > 0
    }

    @Transaction
    suspend fun deleteInstalledModelAndPromoteFallback(model: InstalledModelEntity) {
        deleteInstalledModel(model.modelId)
        deleteDownloadTasksForPath(model.localFilePath)
        if (model.isActiveDefault) {
            val replacement = getLatestModelForRole(model.roleSlot)
            if (replacement != null) {
                clearActiveDefaultForRole(model.roleSlot)
                setActiveDefaultModel(replacement.modelId, model.roleSlot)
            }
        }
    }

    // --- Download Tasks ---
    @Query("SELECT * FROM download_tasks ORDER BY updatedAt DESC, taskId ASC")
    fun observeDownloadTasks(): Flow<List<DownloadTaskEntity>>

    @Query("SELECT * FROM download_tasks WHERE taskId = :taskId LIMIT 1")
    suspend fun getDownloadTask(taskId: String): DownloadTaskEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDownloadTask(task: DownloadTaskEntity)

    @Query("DELETE FROM download_tasks WHERE taskId = :taskId")
    suspend fun deleteDownloadTask(taskId: String)

    @Query("DELETE FROM download_tasks WHERE targetFilePath = :path AND status = 'COMPLETED'")
    suspend fun deleteDownloadTasksForPath(path: String)

    // --- Wipe All Data ---
    @Query("DELETE FROM chat_sessions")
    suspend fun wipeAllSessions()

    @Query("DELETE FROM chat_messages")
    suspend fun wipeAllMessages()

    @Query("DELETE FROM embeddings")
    suspend fun wipeAllEmbeddings()

    @Query("DELETE FROM todo_items")
    suspend fun wipeAllTodos()

    @Query("DELETE FROM notes")
    suspend fun wipeAllNotes()

    @Query("DELETE FROM installed_models")
    suspend fun wipeAllInstalledModels()

    @Query("DELETE FROM download_tasks")
    suspend fun wipeAllDownloadTasks()

    @Transaction
    suspend fun wipeAllTables() {
        wipeAllMessages()
        wipeAllEmbeddings()
        wipeAllSessions()
        wipeAllTodos()
        wipeAllNotes()
        wipeAllMemories()
        clearTaskLogs()
        wipeAllDownloadTasks()
        wipeAllInstalledModels()
    }
}

@Database(
    entities = [
        ChatSessionEntity::class,
        ChatMessageEntity::class,
        EmbeddingEntity::class,
        TodoItemEntity::class,
        NoteEntity::class,
        MemoryEntity::class,
        TaskExecutionLogEntity::class,
        InstalledModelEntity::class,
        DownloadTaskEntity::class
    ],
    version = 3,
    // D25: Configure KSP room.schemaLocation before enabling schema export.
    exportSchema = false
)
abstract class SkyDatabase : RoomDatabase() {
    abstract fun skyDao(): SkyDao

    companion object {
        @Volatile
        private var INSTANCE: SkyDatabase? = null

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `memories` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `content` TEXT NOT NULL,
                        `category` TEXT NOT NULL,
                        `source` TEXT NOT NULL,
                        `isEnabled` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_chat_messages_sessionId_timestamp` " +
                        "ON `chat_messages` (`sessionId`, `timestamp`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_embeddings_sessionId` " +
                        "ON `embeddings` (`sessionId`)"
                )
            }
        }

        fun getInstance(context: Context): SkyDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    SkyDatabase::class.java,
                    "sky_assistant.db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    // D1: Removed fallbackToDestructiveMigrationOnDowngrade(true) to prevent data loss.
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
