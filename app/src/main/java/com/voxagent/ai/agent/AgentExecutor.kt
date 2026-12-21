package com.voxagent.ai.agent

import android.content.Context
import com.voxagent.ai.alarm.ReminderScheduler
import com.voxagent.ai.data.*
import com.voxagent.ai.llm.ChatTurn
import com.voxagent.ai.llm.LlamaEngine
import com.voxagent.ai.llm.ModelManager
import kotlinx.serialization.json.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ScreenContextSnapshot(
    val activeScreen: String,
    val lastModifiedNoteId: Long?,
    val visibleItems: List<VisibleItemRef>
)

data class VisibleItemRef(
    val displayIndex: Int, // #1, #2, #3...
    val entityType: String, // "NOTE", "CHECKLIST_ITEM", "REMINDER"
    val entityId: Long,
    val parentNoteId: Long? = null,
    val label: String
)

class AgentExecutor(
    private val context: Context,
    private val db: VoxDatabase,
    private val engine: LlamaEngine,
    private val modelManager: ModelManager
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val conversationHistory = ArrayDeque<ChatTurn>()
    private var pendingBulkDeletePending = false

    suspend fun handleVoiceUtterance(
        sttText: String,
        screenSnapshot: ScreenContextSnapshot,
        onStopRequested: () -> Unit
    ): String {
        val normalized = sttText.trim().lowercase(Locale.getDefault())

        // 1. Fast-Path Deterministic Router (<10ms)
        if (normalized in setOf("stop", "cancel", "shut up", "quiet")) {
            onStopRequested()
            return ""
        }
        if (normalized == "undo" || normalized == "undo that") {
            return performUndo()
        }
        if (normalized == "read list" || normalized == "read my list" || normalized == "what's on my list") {
            return readVisibleItems(screenSnapshot)
        }
        if (pendingBulkDeletePending && (normalized == "yes" || normalized == "confirm" || normalized == "do it")) {
            pendingBulkDeletePending = false
            return executeBulkDelete(screenSnapshot)
        }
        pendingBulkDeletePending = false

        // 2. Load active model & profile
        if (!modelManager.ensureActiveModelLoaded()) {
            return "No GGUF model is loaded. Open Agent Studio to pick a model."
        }
        modelManager.touchActivity()
        val profile = db.agentProfileDao().getActiveProfileOnce()
            ?: return "No active agent profile configured."

        val renderedUserPrompt = renderUserTemplate(profile.userPromptWrapper, sttText, screenSnapshot)

        // Free-Chat Assistant mode bypasses JSON tool loop
        if (!profile.strictJsonMode) {
            val turns = buildTurns(profile, renderedUserPrompt)
            val reply = engine.generateResponse(
                turns = turns,
                useGrammar = false,
                temperature = profile.temperature,
                topP = profile.topP,
                maxTokens = profile.maxTokens
            ).trim()
            recordMemory(profile.memoryTurns, renderedUserPrompt, reply)
            return reply
        }

        // 3. Multi-Step GBNF Tool Loop (Max 3 iterations)
        var currentObservation = renderedUserPrompt
        var finalSpokenReply = "Done."

        for (step in 0 until 3) {
            val turns = buildTurns(profile, currentObservation)
            val rawJson = engine.generateResponse(
                turns = turns,
                useGrammar = true,
                temperature = profile.temperature,
                topP = profile.topP,
                maxTokens = profile.maxTokens
            )

            val obj = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
                ?: return "I couldn't parse that command."

            val action = obj["action"]?.jsonPrimitive?.contentOrNull ?: "NONE"
            val params = obj["params"]?.jsonObject ?: buildJsonObject {}
            finalSpokenReply = obj["spoken_reply"]?.jsonPrimitive?.contentOrNull ?: "Done."

            if (action == "NONE") {
                recordMemory(profile.memoryTurns, renderedUserPrompt, rawJson)
                return finalSpokenReply
            }

            val toolResult = executeTool(action, params, screenSnapshot)
            if (toolResult.terminal) {
                recordMemory(profile.memoryTurns, renderedUserPrompt, rawJson)
                return toolResult.overrideReply ?: finalSpokenReply
            }
            currentObservation = "TOOL_RESULT ($action): ${toolResult.observation}. Provide final JSON with action NONE."
        }

        return finalSpokenReply
    }

    private data class ToolOutcome(
        val observation: String,
        val terminal: Boolean = true,
        val overrideReply: String? = null
    )
    private suspend fun executeTool(
        action: String,
        params: JsonObject,
        snapshot: ScreenContextSnapshot
    ): ToolOutcome {
        val noteDao = db.noteDao()
        val reminderDao = db.reminderDao()

        return when (action) {
            "CREATE_NOTE" -> {
                val title = params["title"]?.jsonPrimitive?.contentOrNull ?: "Quick Note"
                val content = params["content"]?.jsonPrimitive?.contentOrNull ?: ""
                val isChecklist = params["is_checklist"]?.jsonPrimitive?.booleanOrNull ?: false
                val category = params["category"]?.jsonPrimitive?.contentOrNull ?: NoteCategory.GENERAL.name
                val id = noteDao.upsertNote(
                    NoteEntity(title = title, content = content, category = category, isChecklist = isChecklist)
                )
                if (isChecklist && content.isNotBlank()) {
                    content.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEachIndexed { idx, item ->
                        noteDao.upsertChecklistItem(ChecklistItemEntity(noteId = id, text = item, position = idx))
                    }
                }
                ToolOutcome("Created note #$id")
            }

            "ADD_ITEM" -> {
                val itemText = params["text"]?.jsonPrimitive?.contentOrNull ?: return ToolOutcome("Missing item text")
                val targetList = noteDao.getActiveNotesOnce().firstOrNull { it.isChecklist }
                val noteId = targetList?.id ?: noteDao.upsertNote(
                    NoteEntity(title = "Grocery List", content = "", category = NoteCategory.GROCERY.name, isChecklist = true)
                )
                val existing = noteDao.getChecklistItemsOnce(noteId)
                noteDao.upsertChecklistItem(
                    ChecklistItemEntity(noteId = noteId, text = itemText, position = existing.size)
                )
                ToolOutcome("Added $itemText")
            }

            "APPEND_TEXT" -> {
                val text = params["text"]?.jsonPrimitive?.contentOrNull ?: return ToolOutcome("Missing text")
                val targetId = snapshot.lastModifiedNoteId ?: noteDao.getActiveNotesOnce().firstOrNull()?.id
                val note = noteDao.getActiveNotesOnce().find { it.id == targetId }
                    ?: return ToolOutcome("No note found to append")
                val updatedContent = if (note.content.isBlank()) text else "${note.content}\n$text"
                noteDao.upsertNote(note.copy(content = updatedContent, updatedAtMillis = System.currentTimeMillis()))
                ToolOutcome("Appended text")
            }

            "UPDATE_ITEM" -> {
                val idx = params["index"]?.jsonPrimitive?.intOrNull ?: 1
                val newText = params["text"]?.jsonPrimitive?.contentOrNull ?: return ToolOutcome("Missing replacement text")
                val ref = snapshot.visibleItems.find { it.displayIndex == idx }
                    ?: return ToolOutcome("Item #$idx not visible")
                when (ref.entityType) {
                    "CHECKLIST_ITEM" -> {
                        val items = noteDao.getChecklistItemsOnce(ref.parentNoteId ?: 0L)
                        items.find { it.id == ref.entityId }?.let {
                            noteDao.upsertChecklistItem(it.copy(text = newText))
                        }
                    }
                    "NOTE" -> {
                        noteDao.getActiveNotesOnce().find { it.id == ref.entityId }?.let {
                            noteDao.upsertNote(it.copy(content = newText, updatedAtMillis = System.currentTimeMillis()))
                        }
                    }
                }
                ToolOutcome("Updated #$idx to $newText")
            }

            "DELETE_ITEM" -> {
                val bulk = params["bulk"]?.jsonPrimitive?.booleanOrNull ?: false
                if (bulk) {
                    pendingBulkDeletePending = true
                    return ToolOutcome(
                        observation = "Awaiting user confirmation",
                        terminal = true,
                        overrideReply = "Are you sure you want to delete all ${snapshot.visibleItems.size} items? Say yes to confirm."
                    )
                }
                val idx = params["index"]?.jsonPrimitive?.intOrNull ?: 1
                val ref = snapshot.visibleItems.find { it.displayIndex == idx }
                    ?: return ToolOutcome("Item #$idx not found")
                val now = System.currentTimeMillis()
                when (ref.entityType) {
                    "NOTE" -> noteDao.softDeleteNote(ref.entityId, now)
                    "CHECKLIST_ITEM" -> noteDao.softDeleteChecklistItem(ref.entityId, now)
                    "REMINDER" -> {
                        reminderDao.softDeleteReminder(ref.entityId, now)
                        ReminderScheduler.cancel(context, ref.entityId)
                    }
                }
                ToolOutcome("Deleted #$idx. Say undo within 10 seconds to restore.")
            }
            "CHECK_ITEM" -> {
                val idx = params["index"]?.jsonPrimitive?.intOrNull ?: 1
                val checked = params["checked"]?.jsonPrimitive?.booleanOrNull ?: true
                val ref = snapshot.visibleItems.find { it.displayIndex == idx && it.entityType == "CHECKLIST_ITEM" }
                    ?: return ToolOutcome("Checklist item #$idx not found")
                val items = noteDao.getChecklistItemsOnce(ref.parentNoteId ?: 0L)
                items.find { it.id == ref.entityId }?.let {
                    noteDao.upsertChecklistItem(it.copy(isChecked = checked))
                }
                ToolOutcome("Marked #$idx checked=$checked")
            }

            "SEARCH_NOTES" -> {
                val query = params["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val matches = noteDao.getActiveNotesOnce().filter {
                    it.title.contains(query, true) || it.content.contains(query, true)
                }
                val summary = if (matches.isEmpty()) "No matching notes." else matches.joinToString("; ") { "${it.title}: ${it.content}" }
                ToolOutcome(observation = summary, terminal = false)
            }

            "SET_ALARM" -> {
                val title = params["title"]?.jsonPrimitive?.contentOrNull ?: "Reminder"
                val delayMinutes = params["delay_minutes"]?.jsonPrimitive?.longOrNull ?: 5L
                val triggerAt = System.currentTimeMillis() + (delayMinutes.coerceAtLeast(1L) * 60_000L)
                val id = reminderDao.upsertReminder(ReminderEntity(title = title, triggerAtMillis = triggerAt))
                ReminderScheduler.scheduleExact(context, id, title, triggerAt)
                ToolOutcome("Alarm scheduled in $delayMinutes minutes")
            }

            "SWITCH_MODEL" -> {
                val keyword = params["model_name"]?.jsonPrimitive?.contentOrNull ?: ""
                val res = modelManager.switchModelByKeyword(keyword)
                val msg = res.fold(
                    onSuccess = { "Switched to ${it.displayName}." },
                    onFailure = { it.message ?: "Model switch failed." }
                )
                ToolOutcome(observation = msg, terminal = true, overrideReply = msg)
            }

            "UNDO" -> {
                val msg = performUndo()
                ToolOutcome(observation = msg, terminal = true, overrideReply = msg)
            }

            else -> ToolOutcome("No action")
        }
    }

    suspend fun performUndo(): String {
        val cutoff = System.currentTimeMillis() - 10_000L
        val n = db.noteDao().restoreRecentNotes(cutoff)
        val c = db.noteDao().restoreRecentChecklistItems(cutoff)
        val r = db.reminderDao().restoreRecentReminders(cutoff)
        db.reminderDao().getPendingRemindersOnce()
            .filter { it.triggerAtMillis > System.currentTimeMillis() }
            .forEach { ReminderScheduler.scheduleExact(context, it.id, it.title, it.triggerAtMillis) }
        val total = n + c + r
        return if (total > 0) "Restored $total deleted item(s)." else "Nothing recent to undo."
    }

    private suspend fun executeBulkDelete(snapshot: ScreenContextSnapshot): String {
        val now = System.currentTimeMillis()
        snapshot.visibleItems.forEach { ref ->
            when (ref.entityType) {
                "NOTE" -> db.noteDao().softDeleteNote(ref.entityId, now)
                "CHECKLIST_ITEM" -> db.noteDao().softDeleteChecklistItem(ref.entityId, now)
                "REMINDER" -> {
                    db.reminderDao().softDeleteReminder(ref.entityId, now)
                    ReminderScheduler.cancel(context, ref.entityId)
                }
            }
        }
        return "Deleted ${snapshot.visibleItems.size} items. Say undo within 10 seconds to restore."
    }

    private fun readVisibleItems(snapshot: ScreenContextSnapshot): String {
        if (snapshot.visibleItems.isEmpty()) return "Your ${snapshot.activeScreen.lowercase()} list is currently empty."
        return snapshot.visibleItems.joinToString(". ") { "Number ${it.displayIndex}: ${it.label}" }
    }

    private fun renderUserTemplate(
        wrapper: String,
        sttText: String,
        snapshot: ScreenContextSnapshot
    ): String {
        val nowStr = SimpleDateFormat("EEE, MMM d yyyy h:mm a", Locale.getDefault()).format(Date())
        val itemsStr = if (snapshot.visibleItems.isEmpty()) "none"
        else snapshot.visibleItems.joinToString(" | ") { "#${it.displayIndex} (${it.entityType}): ${it.label}" }

        return wrapper
            .replace("{{CURRENT_TIME}}", nowStr)
            .replace("{{ACTIVE_SCREEN}}", snapshot.activeScreen)
            .replace("{{VISIBLE_ITEMS}}", itemsStr)
            .replace("{{STT_TEXT}}", sttText)
    }

    private fun buildTurns(profile: AgentProfileEntity, userMessage: String): List<ChatTurn> {
        val turns = mutableListOf(ChatTurn("system", profile.systemPrompt))
        if (profile.memoryTurns > 0) {
            turns.addAll(conversationHistory.takeLast(profile.memoryTurns * 2))
        }
        turns.add(ChatTurn("user", userMessage))
        return turns
    }

    private fun recordMemory(maxTurns: Int, userMsg: String, assistantMsg: String) {
        if (maxTurns <= 0) {
            conversationHistory.clear()
            return
        }
        conversationHistory.addLast(ChatTurn("user", userMsg))
        conversationHistory.addLast(ChatTurn("assistant", assistantMsg))
        while (conversationHistory.size > maxTurns * 2) {
            conversationHistory.removeFirst()
        }
    }
}
