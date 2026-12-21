package com.voxagent.ai.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class NoteCategory {
    GENERAL, GROCERY, WORK, PERSONAL
}

@Entity(tableName = "notes")
data class NoteEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val content: String,
    val category: String = NoteCategory.GENERAL.name,
    val isChecklist: Boolean = false,
    val isDeleted: Boolean = false,
    val deletedAtMillis: Long? = null,
    val updatedAtMillis: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "checklist_items",
    foreignKeys = [
        ForeignKey(
            entity = NoteEntity::class,
            parentColumns = ["id"],
            childColumns = ["noteId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("noteId")]
)
data class ChecklistItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val noteId: Long,
    val text: String,
    val isChecked: Boolean = false,
    val position: Int = 0,
    val isDeleted: Boolean = false,
    val deletedAtMillis: Long? = null
)

@Entity(tableName = "reminders")
data class ReminderEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val triggerAtMillis: Long,
    val isCompleted: Boolean = false,
    val isDeleted: Boolean = false,
    val deletedAtMillis: Long? = null
)

@Entity(tableName = "agent_profiles")
data class AgentProfileEntity(
    @PrimaryKey val modelUri: String,
    val displayName: String,
    val fileSizeBytes: Long,
    val isActive: Boolean = false,
    val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
    val userPromptWrapper: String = DEFAULT_USER_WRAPPER,
    val contextLength: Int = 2048,
    val memoryTurns: Int = 2, // 0 = stateless
    val temperature: Float = 0.2f,
    val topP: Float = 0.9f,
    val maxTokens: Int = 256,
    val strictJsonMode: Boolean = true
) {
    companion object {
        const val DEFAULT_SYSTEM_PROMPT = """You are VoxAgent, an offline on-device voice assistant.
Analyze the user's spoken request and live screen context, then output ONLY valid JSON matching the schema:
{"thought":"brief reasoning","action":"TOOL_NAME","params":{...},"spoken_reply":"concise response"}
Valid actions: CREATE_NOTE, ADD_ITEM, APPEND_TEXT, UPDATE_ITEM, DELETE_ITEM, CHECK_ITEM, SEARCH_NOTES, SET_ALARM, SWITCH_MODEL, UNDO, NONE."""

        const val DEFAULT_USER_WRAPPER = """[TIME: {{CURRENT_TIME}}]
[SCREEN: {{ACTIVE_SCREEN}}]
[VISIBLE_ITEMS: {{VISIBLE_ITEMS}}]
USER: {{STT_TEXT}}"""
    }
}

