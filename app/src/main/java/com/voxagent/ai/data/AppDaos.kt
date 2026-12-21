package com.voxagent.ai.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface NoteDao {
    @Query("SELECT * FROM notes WHERE isDeleted = 0 ORDER BY updatedAtMillis DESC")
    fun observeActiveNotes(): Flow<List<NoteEntity>>

    @Query("SELECT * FROM notes WHERE isDeleted = 0 ORDER BY updatedAtMillis DESC")
    suspend fun getActiveNotesOnce(): List<NoteEntity>

    @Query("SELECT * FROM checklist_items WHERE noteId = :noteId AND isDeleted = 0 ORDER BY position ASC, id ASC")
    fun observeChecklistItems(noteId: Long): Flow<List<ChecklistItemEntity>>

    @Query("SELECT * FROM checklist_items WHERE noteId = :noteId AND isDeleted = 0 ORDER BY position ASC, id ASC")
    suspend fun getChecklistItemsOnce(noteId: Long): List<ChecklistItemEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertNote(note: NoteEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertChecklistItem(item: ChecklistItemEntity): Long

    @Query("UPDATE notes SET isDeleted = 1, deletedAtMillis = :now WHERE id = :id")
    suspend fun softDeleteNote(id: Long, now: Long = System.currentTimeMillis())

    @Query("UPDATE checklist_items SET isDeleted = 1, deletedAtMillis = :now WHERE id = :id")
    suspend fun softDeleteChecklistItem(id: Long, now: Long = System.currentTimeMillis())

    @Query("UPDATE notes SET isDeleted = 0, deletedAtMillis = NULL WHERE deletedAtMillis >= :cutoff")
    suspend fun restoreRecentNotes(cutoff: Long): Int

    @Query("UPDATE checklist_items SET isDeleted = 0, deletedAtMillis = NULL WHERE deletedAtMillis >= :cutoff")
    suspend fun restoreRecentChecklistItems(cutoff: Long): Int

    @Query("DELETE FROM notes WHERE isDeleted = 1 AND deletedAtMillis < :cutoff")
    suspend fun purgeExpiredNotes(cutoff: Long)

    @Query("DELETE FROM checklist_items WHERE isDeleted = 1 AND deletedAtMillis < :cutoff")
    suspend fun purgeExpiredChecklistItems(cutoff: Long)
}

@Dao
interface ReminderDao {
    @Query("SELECT * FROM reminders WHERE isDeleted = 0 ORDER BY triggerAtMillis ASC")
    fun observeActiveReminders(): Flow<List<ReminderEntity>>

    @Query("SELECT * FROM reminders WHERE isDeleted = 0 AND isCompleted = 0")
    suspend fun getPendingRemindersOnce(): List<ReminderEntity>

    @Query("SELECT * FROM reminders WHERE id = :id")
    suspend fun getReminderById(id: Long): ReminderEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertReminder(reminder: ReminderEntity): Long

    @Query("UPDATE reminders SET isCompleted = 1 WHERE id = :id")
    suspend fun markCompleted(id: Long)

    @Query("UPDATE reminders SET isDeleted = 1, deletedAtMillis = :now WHERE id = :id")
    suspend fun softDeleteReminder(id: Long, now: Long = System.currentTimeMillis())

    @Query("UPDATE reminders SET isDeleted = 0, deletedAtMillis = NULL WHERE deletedAtMillis >= :cutoff")
    suspend fun restoreRecentReminders(cutoff: Long): Int
}

@Dao
interface AgentProfileDao {
    @Query("SELECT * FROM agent_profiles ORDER BY displayName ASC")
    fun observeAllProfiles(): Flow<List<AgentProfileEntity>>

    @Query("SELECT * FROM agent_profiles ORDER BY displayName ASC")
    suspend fun getAllProfilesOnce(): List<AgentProfileEntity>

    @Query("SELECT * FROM agent_profiles WHERE isActive = 1 LIMIT 1")
    fun observeActiveProfile(): Flow<AgentProfileEntity?>

    @Query("SELECT * FROM agent_profiles WHERE isActive = 1 LIMIT 1")
    suspend fun getActiveProfileOnce(): AgentProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertProfile(profile: AgentProfileEntity)

    @Transaction
    suspend fun setActiveProfile(uri: String) {
        clearActiveFlags()
        activateByUri(uri)
    }

    @Query("UPDATE agent_profiles SET isActive = 0")
    suspend fun clearActiveFlags()

    @Query("UPDATE agent_profiles SET isActive = 1 WHERE modelUri = :uri")
    suspend fun activateByUri(uri: String)
}

