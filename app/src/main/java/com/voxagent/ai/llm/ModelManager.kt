package com.voxagent.ai.llm

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import com.voxagent.ai.data.AgentProfileDao
import com.voxagent.ai.data.AgentProfileEntity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream

sealed interface ModelLoadState {
    data object Unloaded : ModelLoadState
    data class Loading(val modelName: String) : ModelLoadState
    data class Ready(val profile: AgentProfileEntity) : ModelLoadState
    data class Error(val message: String) : ModelLoadState
}

class ModelManager(
    private val context: Context,
    private val engine: LlamaEngine,
    private val profileDao: AgentProfileDao
) {
    companion object {
        private const val THREE_GB_BYTES = 3L * 1024L * 1024L * 1024L
        private const val IDLE_UNLOAD_MS = 3 * 60 * 1000L
        private const val MIN_RAM_FLOOR_BYTES = 450L * 1024L * 1024L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var idleJob: Job? = null

    private val _loadState = MutableStateFlow<ModelLoadState>(ModelLoadState.Unloaded)
    val loadState: StateFlow<ModelLoadState> = _loadState.asStateFlow()

    suspend fun registerAndLoadGguf(uri: Uri): Result<AgentProfileEntity> = withContext(Dispatchers.IO) {
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }

        val (displayName, sizeBytes) = queryFileMeta(uri)
        _loadState.value = ModelLoadState.Loading("Importing $displayName...")

        val modelsDir = File(context.filesDir, "models").apply { mkdirs() }
        val localFile = File(modelsDir, displayName)

        if (!localFile.exists() || (sizeBytes > 0L && localFile.length() != sizeBytes)) {
            val copied = runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(localFile).use { output ->
                        input.copyTo(output, bufferSize = 256 * 1024)
                    }
                }
                localFile.exists() && localFile.length() > 0L
            }.getOrDefault(false)

            if (!copied) {
                val msg = "Failed to copy GGUF from storage ($displayName)"
                _loadState.value = ModelLoadState.Error(msg)
                return@withContext Result.failure(IllegalStateException(msg))
            }
        }

        val existing = profileDao.getAllProfilesOnce().find { it.modelUri == localFile.absolutePath }
        val profile = existing ?: AgentProfileEntity(
            modelUri = localFile.absolutePath,
            displayName = displayName,
            fileSizeBytes = localFile.length(),
            isActive = true
        )
        profileDao.upsertProfile(profile)
        activateProfile(profile)
    }

    suspend fun activateProfile(profile: AgentProfileEntity): Result<AgentProfileEntity> {
        _loadState.value = ModelLoadState.Loading(profile.displayName)

        if (!hasEnoughRam()) {
            val msg = "Low RAM (< 450 MB free) for ${profile.displayName}"
            _loadState.value = ModelLoadState.Error(msg)
            return Result.failure(IllegalStateException(msg))
        }

        val file = File(profile.modelUri)
        if (!file.exists()) {
            val msg = "Model file missing: ${file.name}"
            _loadState.value = ModelLoadState.Error(msg)
            return Result.failure(IllegalStateException(msg))
        }

        val ok = engine.loadModelFromPath(file.absolutePath, profile.contextLength)
        return if (ok) {
            profileDao.setActiveProfile(profile.modelUri)
            val updated = profile.copy(isActive = true)
            _loadState.value = ModelLoadState.Ready(updated)
            scheduleIdleUnloadIfLarge(updated)
            Result.success(updated)
        } else {
            val errDetail = LlamaEngine.nativeLoadError ?: "llama_model_load_from_file returned false"
            val msg = "Load failed (${profile.displayName}): $errDetail"
            _loadState.value = ModelLoadState.Error(msg)
            Result.failure(RuntimeException(msg))
        }
    }

    suspend fun switchModelByKeyword(keyword: String): Result<AgentProfileEntity> {
        val all = profileDao.getAllProfilesOnce()
        val match = all.firstOrNull {
            it.displayName.contains(keyword, ignoreCase = true)
        } ?: return Result.failure(NoSuchElementException("No imported GGUF matching '$keyword'"))
        return activateProfile(match)
    }

    suspend fun ensureActiveModelLoaded(): Boolean {
        val active = profileDao.getActiveProfileOnce() ?: return false
        if (engine.isModelLoaded && _loadState.value is ModelLoadState.Ready) {
            scheduleIdleUnloadIfLarge(active)
            return true
        }
        return activateProfile(active).isSuccess
    }

    fun touchActivity() {
        val current = (_loadState.value as? ModelLoadState.Ready)?.profile ?: return
        scheduleIdleUnloadIfLarge(current)
    }

    private fun scheduleIdleUnloadIfLarge(profile: AgentProfileEntity) {
        idleJob?.cancel()
        if (profile.fileSizeBytes >= THREE_GB_BYTES) {
            idleJob = scope.launch {
                delay(IDLE_UNLOAD_MS)
                engine.unloadModel()
                _loadState.value = ModelLoadState.Unloaded
            }
        }
    }

    private fun hasEnoughRam(): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        return !memInfo.lowMemory && memInfo.availMem >= MIN_RAM_FLOOR_BYTES
    }

    private fun queryFileMeta(uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "model.gguf"
        var size = 0L
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (cursor.moveToFirst()) {
                if (nameIdx >= 0) name = cursor.getString(nameIdx)
                if (sizeIdx >= 0) size = cursor.getLong(sizeIdx)
            }
        }
        return name to size
    }
}

