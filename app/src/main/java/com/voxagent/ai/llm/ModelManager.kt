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
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var idleJob: Job? = null

    private val _loadState = MutableStateFlow<ModelLoadState>(ModelLoadState.Unloaded)
    val loadState: StateFlow<ModelLoadState> = _loadState.asStateFlow()

    suspend fun registerAndLoadGguf(uri: Uri): Result<AgentProfileEntity> {
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }

        val (displayName, sizeBytes) = queryFileMeta(uri)
        val existing = profileDao.getAllProfilesOnce().find { it.modelUri == uri.toString() }
        val profile = existing ?: AgentProfileEntity(
            modelUri = uri.toString(),
            displayName = displayName,
            fileSizeBytes = sizeBytes,
            isActive = true
        )
        profileDao.upsertProfile(profile)
        return activateProfile(profile)
    }

    suspend fun activateProfile(profile: AgentProfileEntity): Result<AgentProfileEntity> {
        _loadState.value = ModelLoadState.Loading(profile.displayName)

        if (!hasEnoughRam(profile.fileSizeBytes)) {
            val msg = "Insufficient free RAM for ${profile.displayName} (${profile.fileSizeBytes / (1024 * 1024)} MB)."
            _loadState.value = ModelLoadState.Error(msg)
            return Result.failure(IllegalStateException(msg))
        }

        val ok = engine.loadModelFromUri(Uri.parse(profile.modelUri), profile.contextLength)
        return if (ok) {
            profileDao.setActiveProfile(profile.modelUri)
            val updated = profile.copy(isActive = true)
            _loadState.value = ModelLoadState.Ready(updated)
            scheduleIdleUnloadIfLarge(updated)
            Result.success(updated)
        } else {
            val msg = "Failed to memory-map GGUF: ${profile.displayName}"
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

    private fun hasEnoughRam(modelBytes: Long): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val requiredHeadroom = (modelBytes * 1.15).toLong() + (512L * 1024L * 1024L)
        return !memInfo.lowMemory && memInfo.availMem >= requiredHeadroom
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

