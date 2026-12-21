package com.voxagent.ai.llm

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class ChatTurn(val role: String, val content: String)

class LlamaEngine(private val context: Context) {

    companion object {
        private const val TAG = "LlamaEngine"

        @Volatile
        private var nativeLibLoaded = false

        @Volatile
        var nativeLoadError: String? = null
            private set

        @Synchronized
        fun ensureNativeLoaded(): Boolean {
            if (nativeLibLoaded) return true
            return runCatching {
                System.loadLibrary("voxagent_jni")
                nativeLibLoaded = true
                true
            }.getOrElse { t ->
                nativeLoadError = "${t::class.simpleName}: ${t.message}"
                Log.e(TAG, "Failed to load voxagent_jni", t)
                false
            }
        }

        const val TOOL_CALL_GBNF = """
root   ::= "{" ws "\"thought\"" ws ":" ws string "," ws "\"action\"" ws ":" ws action "," ws "\"params\"" ws ":" ws object "," ws "\"spoken_reply\"" ws ":" ws string ws "}"
action ::= "\"CREATE_NOTE\"" | "\"ADD_ITEM\"" | "\"APPEND_TEXT\"" | "\"UPDATE_ITEM\"" | "\"DELETE_ITEM\"" | "\"CHECK_ITEM\"" | "\"SEARCH_NOTES\"" | "\"SET_ALARM\"" | "\"SWITCH_MODEL\"" | "\"UNDO\"" | "\"NONE\""
object ::= "{" ws ( pair ( "," ws pair )* )? ws "}"
pair   ::= string ws ":" ws value
value  ::= string | number | "true" | "false" | "null"
string ::= "\"" ( [^"\\\x00-\x1F] | "\\" ( ["\\/bfnrt] | "u" [0-9a-fA-F]{4} ) )* "\""
number ::= "-"? ( [0-9] | [1-9] [0-9]* ) ( "." [0-9]+ )?
ws     ::= [ \t\n\r]*
"""
    }

    private val engineMutex = Mutex()
    private var activePfd: ParcelFileDescriptor? = null
    private var backendInitialized = false

    @Volatile var isModelLoaded: Boolean = false
        private set

    private fun ensureBackendReady(): Boolean {
        if (!ensureNativeLoaded()) return false
        if (!backendInitialized) {
            nativeInitBackend()
            backendInitialized = true
        }
        return true
    }

    suspend fun loadModelFromUri(uri: Uri, nCtx: Int): Boolean = withContext(Dispatchers.IO) {
        engineMutex.withLock {
            if (!ensureBackendReady()) return@withLock false
            unloadInternal()
            val pfd = runCatching {
                context.contentResolver.openFileDescriptor(uri, "r")
            }.getOrNull() ?: return@withLock false

            val threads = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 6)
            val success = nativeLoadModelFd(pfd.fd, nCtx, threads)
            if (success) {
                activePfd = pfd
                isModelLoaded = true
            } else {
                pfd.close()
                isModelLoaded = false
            }
            success
        }
    }

    suspend fun unloadModel() = withContext(Dispatchers.IO) {
        engineMutex.withLock {
            if (backendInitialized) {
                unloadInternal()
            }
        }
    }

    private fun unloadInternal() {
        nativeUnloadModel()
        runCatching { activePfd?.close() }
        activePfd = null
        isModelLoaded = false
    }

    suspend fun resetMemory() = withContext(Dispatchers.IO) {
        engineMutex.withLock {
            if (backendInitialized) {
                nativeResetKvCache()
            }
        }
    }

    suspend fun generateResponse(
        turns: List<ChatTurn>,
        useGrammar: Boolean,
        temperature: Float,
        topP: Float,
        maxTokens: Int
    ): String = withContext(Dispatchers.IO) {
        engineMutex.withLock {
            if (!ensureBackendReady() || !isModelLoaded) {
                val err = nativeLoadError ?: "Please load a GGUF model in Agent Studio first."
                return@withLock """{"thought":"not ready","action":"NONE","params":{},"spoken_reply":"$err"}"""
            }
            val roles = turns.map { it.role }.toTypedArray()
            val contents = turns.map { it.content }.toTypedArray()
            val formattedPrompt = nativeApplyChatTemplate(roles, contents)
            val grammar = if (useGrammar) TOOL_CALL_GBNF else null
            nativeGenerate(formattedPrompt, grammar, temperature, topP, maxTokens)
        }
    }

    private external fun nativeInitBackend()
    private external fun nativeLoadModelFd(fd: Int, nCtx: Int, nThreads: Int): Boolean
    private external fun nativeUnloadModel()
    private external fun nativeResetKvCache()
    private external fun nativeApplyChatTemplate(roles: Array<String>, contents: Array<String>): String
    private external fun nativeGenerate(
        prompt: String,
        grammar: String?,
        temp: Float,
        topP: Float,
        maxTokens: Int
    ): String
}
