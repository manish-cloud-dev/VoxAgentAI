package com.voxagent.ai.data

import android.app.Application
import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        NoteEntity::class,
        ChecklistItemEntity::class,
        ReminderEntity::class,
        AgentProfileEntity::class
    ],
    version = 1,
    exportSchema = true
)
abstract class VoxDatabase : RoomDatabase() {
    abstract fun noteDao(): NoteDao
    abstract fun reminderDao(): ReminderDao
    abstract fun agentProfileDao(): AgentProfileDao

    companion object {
        @Volatile private var INSTANCE: VoxDatabase? = null

        fun getInstance(context: Context): VoxDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    VoxDatabase::class.java,
                    "voxagent_ai.db"
                ).build().also { INSTANCE = it }
            }
        }
    }
}

class VoxAgentApp : Application() {
    val database: VoxDatabase by lazy { VoxDatabase.getInstance(this) }
}

