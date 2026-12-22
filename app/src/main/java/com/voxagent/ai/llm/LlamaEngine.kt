package com.voxagent.ai.llm

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class ChatTurn(val role: String, val content: String)

class LlamaEngine {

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
array  ::= "[" ws ( value ( "," ws value )* )? ws "]"
pair   ::= string ws ":" ws value
value  ::= string | number | object | array | "true" | "false" | "null"
string ::= "\"" ( [^"\\\x00-\x1F] | "\\" ( ["\\/bfnrt] | "u" [0-9a-fA-F]{4} ) )* "\""
number ::= "-"? ( [0-9] | [1-9] [0-9]* ) ( "." [0-9]+ )?
ws     ::= [ \t\n\r]*
"""
    }

    private val engineMutex = Mutex()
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

    suspend fun loadModelFromPath(filePath: String, nCtx: Int): Boolean = withContext(Dispatchers.IO) {
        engineMutex.withLock {
            if (!ensureBackendReady()) return@withLock false
            nativeUnloadModel()
            val threads = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 4)
            val success = nativeLoadModelPath(filePath, nCtx, threads)
            isModelLoaded = success
            success
        }
    }

    suspend fun unloadModel() = withContext(Dispatchers.IO) {
        engineMutex.withLock {
            if (backendInitialized) {
                nativeUnloadModel()
            }
            isModelLoaded = false
        }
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
    private external fun nativeLoadModelPath(modelPath: String, nCtx: Int, nThreads: Int): Boolean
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

