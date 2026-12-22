package com.voxagent.ai.agent

import android.content.Context
import com.voxagent.ai.alarm.ReminderScheduler
import com.voxagent.ai.data.*
import com.voxagent.ai.llm.ChatTurn
import com.voxagent.ai.llm.LlamaEngine
import com.voxagent.ai.llm.ModelManager
import kotlinx.serialization.json.*
import java.text.SimpleDateFormat
import java.util.Calendar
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
        onStopRequested: () -> Unit,
        onTabHint: ((String) -> Unit)? = null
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

            val toolResult = executeTool(action, params, screenSnapshot, onTabHint)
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
        snapshot: ScreenContextSnapshot,
        onTabHint: ((String) -> Unit)?
    ): ToolOutcome {
        val noteDao = db.noteDao()
        val reminderDao = db.reminderDao()

        return when (action) {
            "CREATE_NOTE" -> {
                val title = params.strParam("title", "name", "heading") ?: "Note"
                val content = params.strParam("content", "text", "body", "note") ?: ""
                val category = params.strParam("category") ?: NoteCategory.GENERAL.name
                val rawItems = params.strListParam("items", "list")
                val isChecklist = rawItems.isNotEmpty() ||
                        params.boolParam("is_checklist", "checklist") ||
                        category.equals("GROCERY", true) ||
                        title.contains("list", ignoreCase = true) ||
                        title.contains("grocery", ignoreCase = true)

                if (isChecklist) {
                    val itemsToAdd = if (rawItems.isNotEmpty()) rawItems else splitSpokenItems(content)
                    val targetList = noteDao.getActiveNotesOnce().firstOrNull { it.isChecklist }
                    val noteId = targetList?.id ?: noteDao.upsertNote(
                        NoteEntity(
                            title = if (title.equals("Note", true) || title.equals("Quick Note", true)) "Grocery List" else title,
                            content = "",
                            category = NoteCategory.GROCERY.name,
                            isChecklist = true
                        )
                    )
                    var pos = noteDao.getChecklistItemsOnce(noteId).size
                    itemsToAdd.forEach { item ->
                        noteDao.upsertChecklistItem(ChecklistItemEntity(noteId = noteId, text = item, position = pos++))
                    }
                    onTabHint?.invoke("LISTS")
                    ToolOutcome("Added ${itemsToAdd.size} item(s) to list")
                } else {
                    val id = noteDao.upsertNote(
                        NoteEntity(
                            title = title,
                            content = content,
                            category = category,
                            isChecklist = false
                        )
                    )
                    onTabHint?.invoke("NOTES")
                    ToolOutcome("Created note #$id")
                }
            }

            "ADD_ITEM" -> {
                val listName = params.strParam("list_name", "title", "category") ?: "Grocery List"
                val rawItems = params.strListParam("items", "list")
                val singleText = params.strParam("text", "item", "content", "name") ?: ""
                val itemsToAdd = if (rawItems.isNotEmpty()) rawItems else splitSpokenItems(singleText)
                if (itemsToAdd.isEmpty()) return ToolOutcome("Missing item text")

                val targetList = noteDao.getActiveNotesOnce().firstOrNull { it.isChecklist }
                val noteId = targetList?.id ?: noteDao.upsertNote(
                    NoteEntity(title = listName, content = "", category = NoteCategory.GROCERY.name, isChecklist = true)
                )
                var pos = noteDao.getChecklistItemsOnce(noteId).size
                itemsToAdd.forEach { item ->
                    noteDao.upsertChecklistItem(ChecklistItemEntity(noteId = noteId, text = item, position = pos++))
                }
                onTabHint?.invoke("LISTS")
                ToolOutcome("Added ${itemsToAdd.joinToString(", ")}")
            }

            "APPEND_TEXT" -> {
                val text = params.strParam("text", "content", "note", "body")
                    ?: return ToolOutcome("Missing text")
                val targetId = snapshot.lastModifiedNoteId ?: noteDao.getActiveNotesOnce().firstOrNull { !it.isChecklist }?.id
                val note = noteDao.getActiveNotesOnce().find { it.id == targetId }
                    ?: return ToolOutcome("No note found to append")
                val updatedContent = if (note.content.isBlank()) text else "${note.content}\n$text"
                noteDao.upsertNote(note.copy(content = updatedContent, updatedAtMillis = System.currentTimeMillis()))
                onTabHint?.invoke("NOTES")
                ToolOutcome("Appended text")
            }

            "UPDATE_ITEM" -> {
                val idx = params.intParam("index", "number", "id") ?: 1
                val newText = params.strParam("text", "new_text", "content", "item", "name")
                    ?: return ToolOutcome("Missing replacement text")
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
                val bulk = params.boolParam("bulk", "all", "delete_all")
                if (bulk) {
                    pendingBulkDeletePending = true
                    return ToolOutcome(
                        observation = "Awaiting user confirmation",
                        terminal = true,
                        overrideReply = "Are you sure you want to delete all ${snapshot.visibleItems.size} items? Say yes to confirm."
                    )
                }
                val idx = params.intParam("index", "number", "id")
                    ?: return ToolOutcome("Please specify which item number to delete.")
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
                val idx = params.intParam("index", "number", "id") ?: 1
                val checked = if (params.containsKey("checked")) params.boolParam("checked") else true
                val ref = snapshot.visibleItems.find { it.displayIndex == idx && it.entityType == "CHECKLIST_ITEM" }
                    ?: return ToolOutcome("Checklist item #$idx not found")
                val items = noteDao.getChecklistItemsOnce(ref.parentNoteId ?: 0L)
                items.find { it.id == ref.entityId }?.let {
                    noteDao.upsertChecklistItem(it.copy(isChecked = checked))
                }
                ToolOutcome("Marked #$idx checked=$checked")
            }

            "SEARCH_NOTES" -> {
                val query = params.strParam("query", "text", "keyword").orEmpty()
                val matches = noteDao.getActiveNotesOnce().filter {
                    it.title.contains(query, true) || it.content.contains(query, true)
                }
                val summary = if (matches.isEmpty()) "No matching notes." else matches.joinToString("; ") { "${it.title}: ${it.content}" }
                ToolOutcome(observation = summary, terminal = false)
            }

            "SET_ALARM" -> {
                val title = params.strParam("title", "text", "name", "reminder") ?: "Reminder"
                val delayMinutes = params.longParam("delay_minutes", "minutes", "delay", "duration")
                val time24h = params.strParam("time_24h", "time", "at")

                val triggerAt = resolveAlarmTimestamp(delayMinutes, time24h)
                val id = reminderDao.upsertReminder(ReminderEntity(title = title, triggerAtMillis = triggerAt))
                ReminderScheduler.scheduleExact(context, id, title, triggerAt)
                onTabHint?.invoke("ALARMS")
                val formatted = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(triggerAt))
                ToolOutcome(
                    observation = "Alarm set for $formatted",
                    terminal = true,
                    overrideReply = "Reminder '$title' set for $formatted."
                )
            }

            "SWITCH_MODEL" -> {
                val keyword = params.strParam("model_name", "name", "model") ?: ""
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

    private fun JsonObject.strParam(vararg keys: String): String? {
        for (k in keys) {
            val v = this[k]?.jsonPrimitive?.contentOrNull?.trim()
            if (!v.isNullOrEmpty() && v != "null") return v
        }
        return null
    }

    private fun JsonObject.strListParam(vararg keys: String): List<String> {
        for (k in keys) {
            val arr = this[k] as? JsonArray ?: continue
            val list = arr.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                .filter { it.isNotEmpty() && it != "null" }
            if (list.isNotEmpty()) return list
        }
        return emptyList()
    }

    private fun JsonObject.boolParam(vararg keys: String): Boolean {
        for (k in keys) {
            val p = this[k]?.jsonPrimitive ?: continue
            p.booleanOrNull?.let { return it }
            val s = p.contentOrNull?.lowercase()
            if (s == "true" || s == "1" || s == "yes") return true
        }
        return false
    }

    private fun JsonObject.intParam(vararg keys: String): Int? {
        for (k in keys) {
            val p = this[k]?.jsonPrimitive ?: continue
            p.intOrNull?.let { return it }
            p.contentOrNull?.toIntOrNull()?.let { return it }
        }
        return null
    }

    private fun JsonObject.longParam(vararg keys: String): Long? {
        for (k in keys) {
            val p = this[k]?.jsonPrimitive ?: continue
            p.longOrNull?.let { return it }
            p.contentOrNull?.toLongOrNull()?.let { return it }
        }
        return null
    }

    private fun splitSpokenItems(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        return raw.split(Regex("[,\\n]+|\\band\\b", RegexOption.IGNORE_CASE))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    private fun resolveAlarmTimestamp(delayMinutes: Long?, time24h: String?): Long {
        val now = System.currentTimeMillis()
        if (delayMinutes != null && delayMinutes > 0L) {
            return now + delayMinutes * 60_000L
        }
        if (!time24h.isNullOrBlank()) {
            val match = Regex("(\\d{1,2}):(\\d{2})").find(time24h)
            if (match != null) {
                var hour = match.groupValues[1].toIntOrNull() ?: 0
                val min = match.groupValues[2].toIntOrNull() ?: 0
                if (time24h.contains("pm", ignoreCase = true) && hour < 12) hour += 12
                if (time24h.contains("am", ignoreCase = true) && hour == 12) hour = 0

                val cal = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, hour)
                    set(Calendar.MINUTE, min)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                    if (timeInMillis <= now) {
                        add(Calendar.DAY_OF_YEAR, 1)
                    }
                }
                return cal.timeInMillis
            }
        }
        return now + 5 * 60_000L
    }
}
