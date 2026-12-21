package com.voxagent.ai.llm

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class ChatTurn(val role: String, val content: String)

class LlamaEngine(private val context: Context) {

    companion object {
        init {
            System.loadLibrary("voxagent_jni")
        }

        // GBNF grammar guaranteeing strict JSON tool schema output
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
    @Volatile var isModelLoaded: Boolean = false
        private set

    init {
        nativeInitBackend()
    }

    suspend fun loadModelFromUri(uri: Uri, nCtx: Int): Boolean = withContext(Dispatchers.IO) {
        engineMutex.withLock {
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
            unloadInternal()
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
            nativeResetKvCache()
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
            if (!isModelLoaded) {
                return@withLock """{"thought":"no model","action":"NONE","params":{},"spoken_reply":"Please load a GGUF model in Agent Studio first."}"""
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
