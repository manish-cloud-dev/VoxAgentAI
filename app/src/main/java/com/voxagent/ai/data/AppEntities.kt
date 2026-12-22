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
        const val DEFAULT_SYSTEM_PROMPT = """You are VoxAgent, an offline voice assistant. Output ONLY valid JSON:
{"thought":"short reason","action":"TOOL","params":{...},"spoken_reply":"short confirmation"}

TOOLS & EXACT PARAMS:
1. CREATE_NOTE: {"title":"Note Title","content":"Full multi-line note text"}
2. APPEND_TEXT: {"text":"Paragraph to append to existing note"} (Use when user says add more to note / append / continue note)
3. ADD_ITEM: {"list_name":"Grocery List","items":["item 1","item 2"]} (Use for ANY list, shopping, or grocery items—ALWAYS split multiple items into the items array!)
4. UPDATE_ITEM: {"index":1,"text":"new text"}
5. DELETE_ITEM: {"index":1} (ONLY use when user explicitly says delete/remove + item number)
6. CHECK_ITEM: {"index":1,"checked":true}
7. SET_ALARM: {"title":"Reminder label","delay_minutes":15,"time_24h":"HH:mm"}
8. UNDO: {}
9. NONE: {}"""

        const val DEFAULT_USER_WRAPPER = """[TIME: {{CURRENT_TIME}}]
[SCREEN: {{ACTIVE_SCREEN}}]
[VISIBLE_ITEMS: {{VISIBLE_ITEMS}}]
USER: {{STT_TEXT}}"""
    }

}

