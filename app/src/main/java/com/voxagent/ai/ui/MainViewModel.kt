package com.voxagent.ai.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.voxagent.ai.agent.AgentExecutor
import com.voxagent.ai.agent.ScreenContextSnapshot
import com.voxagent.ai.agent.VisibleItemRef
import com.voxagent.ai.data.*
import com.voxagent.ai.llm.LlamaEngine
import com.voxagent.ai.llm.ModelLoadState
import com.voxagent.ai.llm.ModelManager
import com.voxagent.ai.voice.SpeechManager
import com.voxagent.ai.voice.VoiceState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

enum class ActiveTab(val label: String) {
    NOTES("Notes"),
    LISTS("Lists"),
    ALARMS("Alarms")
}

data class NoteWithItems(
    val note: NoteEntity,
    val items: List<ChecklistItemEntity>
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val db = VoxDatabase.getInstance(application)
    private val llamaEngine = LlamaEngine()
    val modelManager = ModelManager(application, llamaEngine, db.agentProfileDao())
    val speechManager = SpeechManager(application)
    private val agentExecutor = AgentExecutor(application, db, llamaEngine, modelManager)

    private val _activeTab = MutableStateFlow(ActiveTab.NOTES)
    val activeTab: StateFlow<ActiveTab> = _activeTab.asStateFlow()

    private val _lastAgentReply = MutableStateFlow("Tap the bottom zone and speak.")
    val lastAgentReply: StateFlow<String> = _lastAgentReply.asStateFlow()

    val voiceState: StateFlow<VoiceState> = speechManager.voiceState
    val partialTranscript: StateFlow<String> = speechManager.partialTranscript
    val modelLoadState: StateFlow<ModelLoadState> = modelManager.loadState

    val allProfiles: StateFlow<List<AgentProfileEntity>> = db.agentProfileDao()
        .observeAllProfiles()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeProfile: StateFlow<AgentProfileEntity?> = db.agentProfileDao()
        .observeActiveProfile()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    @OptIn(ExperimentalCoroutinesApi::class)
    val notesWithItems: StateFlow<List<NoteWithItems>> = db.noteDao()
        .observeActiveNotes()
        .flatMapLatest { notes ->
            if (notes.isEmpty()) flowOf(emptyList())
            else combine(
                notes.map { note ->
                    db.noteDao().observeChecklistItems(note.id).map { items ->
                        NoteWithItems(note, items)
                    }
                }
            ) { it.toList() }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val reminders: StateFlow<List<ReminderEntity>> = db.reminderDao()
        .observeActiveReminders()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        viewModelScope.launch {
            modelManager.ensureActiveModelLoaded()
        }
    }

    fun selectTab(tab: ActiveTab) {
        _activeTab.value = tab
    }

    fun onTapToListen() {
        when (voiceState.value) {
            VoiceState.SPEAKING -> {
                // Immediate TTS barge-in -> start listening
                startVoiceTurn()
            }
            VoiceState.LISTENING -> {
                speechManager.stopListening()
            }
            VoiceState.IDLE -> {
                startVoiceTurn()
            }
            VoiceState.THINKING -> Unit
        }
    }

    private fun startVoiceTurn() {
        speechManager.startListening { finalStt ->
            viewModelScope.launch {
                val snapshot = buildLiveScreenSnapshot()
                
                val reply = agentExecutor.handleVoiceUtterance(
                    sttText = finalStt,
                    screenSnapshot = snapshot,
                    onStopRequested = { speechManager.stopSpeaking() },
                    onTabHint = { tabName ->
                    runCatching { selectTab(ActiveTab.valueOf(tabName)) }
                    }
                )

                if (reply.isNotBlank()) {
                    _lastAgentReply.value = reply
                    speechManager.speak(reply)
                } else {
                    speechManager.stopSpeaking()
                }
            }
        }
    }

    private fun buildLiveScreenSnapshot(): ScreenContextSnapshot {
        val tab = _activeTab.value
        val refs = mutableListOf<VisibleItemRef>()
        var idx = 1

        when (tab) {
            ActiveTab.NOTES -> {
                notesWithItems.value.filter { !it.note.isChecklist }.forEach { nwi ->
                    refs.add(
                        VisibleItemRef(
                            displayIndex = idx++,
                            entityType = "NOTE",
                            entityId = nwi.note.id,
                            label = "${nwi.note.title}: ${nwi.note.content}"
                        )
                    )
                }
            }
            ActiveTab.LISTS -> {
                notesWithItems.value.filter { it.note.isChecklist }.forEach { nwi ->
                    nwi.items.forEach { item ->
                        refs.add(
                            VisibleItemRef(
                                displayIndex = idx++,
                                entityType = "CHECKLIST_ITEM",
                                entityId = item.id,
                                parentNoteId = nwi.note.id,
                                label = "${item.text} (${if (item.isChecked) "checked" else "unchecked"})"
                            )
                        )
                    }
                }
            }
            ActiveTab.ALARMS -> {
                reminders.value.forEach { rem ->
                    refs.add(
                        VisibleItemRef(
                            displayIndex = idx++,
                            entityType = "REMINDER",
                            entityId = rem.id,
                            label = rem.title
                        )
                    )
                }
            }
        }

        val lastNoteId = notesWithItems.value.maxByOrNull { it.note.updatedAtMillis }?.note?.id
        return ScreenContextSnapshot(
            activeScreen = tab.name,
            lastModifiedNoteId = lastNoteId,
            visibleItems = refs
        )
    }

    fun triggerUndo() {
        viewModelScope.launch {
            val msg = agentExecutor.performUndo()
            _lastAgentReply.value = msg
            speechManager.speak(msg)
        }
    }

    fun toggleChecklistItem(item: ChecklistItemEntity) {
        viewModelScope.launch {
            db.noteDao().upsertChecklistItem(item.copy(isChecked = !item.isChecked))
        }
    }

    fun importGgufModel(uri: Uri) {
        viewModelScope.launch {
            modelManager.registerAndLoadGguf(uri)
        }
    }

    fun activateModel(profile: AgentProfileEntity) {
        viewModelScope.launch {
            modelManager.activateProfile(profile)
        }
    }

    fun saveProfileConfig(updated: AgentProfileEntity) {
        viewModelScope.launch {
            db.agentProfileDao().upsertProfile(updated)
            if (updated.isActive) {
                modelManager.activateProfile(updated)
            }
        }
    }

    fun resetKvCache() {
        viewModelScope.launch {
            llamaEngine.resetMemory()
            _lastAgentReply.value = "KV-cache cleared."
        }
    }

    override fun onCleared() {
        speechManager.release()
        viewModelScope.launch { llamaEngine.unloadModel() }
        super.onCleared()
    }
}
