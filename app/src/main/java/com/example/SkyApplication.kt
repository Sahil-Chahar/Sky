package com.example

import android.app.Application
import android.content.ComponentCallbacks2
import android.util.Log
import com.example.data.local.SkyDatabase
import com.example.data.local.SkyEncryptedPrefs
import com.example.data.repository.SkyRepository
import com.example.engine.InferenceBroker
import com.example.hub.HuggingFaceHubClient
import com.example.hub.ModelDownloadManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

class SkyApplication : Application() {

    lateinit var database: SkyDatabase
        private set

    lateinit var encryptedPrefs: SkyEncryptedPrefs
        private set

    lateinit var repository: SkyRepository
        private set

    lateinit var inferenceBroker: InferenceBroker
        private set

    lateinit var hubClient: HuggingFaceHubClient
        private set

    lateinit var downloadManager: ModelDownloadManager
        private set

    /** I20: Signals ViewModel/callers when startup bootstrap has finished without racing it. */
    val bootstrapComplete = CompletableDeferred<Unit>()

    private val appScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t ->
            Log.e(TAG, "Unhandled appScope error", t)
        }
    )

    override fun onCreate() {
        super.onCreate()
        instance = this

        val modelsDir = File(filesDir, "models")
        database = SkyDatabase.getInstance(this)
        encryptedPrefs = SkyEncryptedPrefs(this)
        repository = SkyRepository(
            dao = database.skyDao(),
            modelsDir = modelsDir,
            onAfterWipeCheckpoint = {
                // D8: Truncate WAL and vacuum freed pages after wipe so deleted rows cannot persist.
                try {
                    val sqlDb = database.openHelper.writableDatabase
                    sqlDb.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
                    sqlDb.execSQL("VACUUM")
                } catch (t: Throwable) {
                    Log.w(TAG, "Post-wipe WAL checkpoint/VACUUM failed: ${t.javaClass.simpleName}")
                }
            }
        )
        inferenceBroker = InferenceBroker(
            context = this,
            repository = repository,
            encryptedPrefs = encryptedPrefs,
            modelsDir = modelsDir
        )
        hubClient = HuggingFaceHubClient()
        downloadManager = ModelDownloadManager(
            context = this,
            repository = repository,
            encryptedPrefs = encryptedPrefs,
            modelsDir = modelsDir
        )

        appScope.launch {
            try {
                modelsDir.mkdirs()
                inferenceBroker.ensureDefaultModelsBootstrapped()
                inferenceBroker.warmUpNeedleAndWhistle()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Startup bootstrap failed", t)
            } finally {
                bootstrapComplete.complete(Unit)
            }
        }
    }

    // PERF-S5 / I4: Do not unload the model on UI_HIDDEN/RUNNING_LOW app switches.
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE) {
            inferenceBroker.onTrimMemory()
        }
    }

    companion object {
        private const val TAG = "SkyApplication"

        @Volatile
        private var instance: SkyApplication? = null

        fun from(context: android.content.Context): SkyApplication {
            val app = context.applicationContext
            if (app is SkyApplication) return app
            return instance ?: throw IllegalStateException("SkyApplication not initialized")
        }
    }
}
