package com.voxagent.ai.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxagent.ai.data.ChecklistItemEntity
import com.voxagent.ai.data.ReminderEntity
import com.voxagent.ai.llm.ModelLoadState
import com.voxagent.ai.voice.VoiceState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceHomeScreen(
    viewModel: MainViewModel,
    onOpenStudio: () -> Unit
) {
    val activeTab by viewModel.activeTab.collectAsState()
    val voiceState by viewModel.voiceState.collectAsState()
    val partialStt by viewModel.partialTranscript.collectAsState()
    val lastReply by viewModel.lastAgentReply.collectAsState()
    val modelState by viewModel.modelLoadState.collectAsState()
    val notesWithItems by viewModel.notesWithItems.collectAsState()
    val reminders by viewModel.reminders.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0E14))
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        TopAppBar(
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF0B0E14)),
            title = {
                Column {
                    Text("VoxAgent AI", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                    val modelLabel = when (val s = modelState) {
                        is ModelLoadState.Ready -> "GGUF: ${s.profile.displayName}"
                        is ModelLoadState.Loading -> "Loading ${s.modelName}..."
                        is ModelLoadState.Error -> "Model Error ${s.message}"
                        ModelLoadState.Unloaded -> "No Model Loaded"
                    }
                    Text(
                        text = modelLabel,
                        color = if (modelState is ModelLoadState.Ready) Color(0xFF38BDF8) else Color(0xFFF59E0B),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            },
            actions = {
                IconButton(onClick = { viewModel.triggerUndo() }) {
                    Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "Undo", tint = Color(0xFF94A3B8))
                }
                IconButton(onClick = onOpenStudio) {
                    Icon(Icons.Default.Tune, contentDescription = "Agent Studio", tint = Color(0xFF38BDF8))
                }
            }
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ActiveTab.entries.forEach { tab ->
                val selected = tab == activeTab
                FilterChip(
                    selected = selected,
                    onClick = { viewModel.selectTab(tab) },
                    label = { Text(tab.label, fontWeight = FontWeight.SemiBold) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = Color(0xFF1E293B),
                        selectedLabelColor = Color(0xFF38BDF8),
                        labelColor = Color(0xFF94A3B8)
                    ),
                    modifier = Modifier.weight(1f)
                )
            }
        }
        Box(
            modifier = Modifier
                .weight(0.70f)
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
        ) {
            when (activeTab) {
                ActiveTab.NOTES -> {
                    val notes = notesWithItems.filter { !it.note.isChecklist }
                    if (notes.isEmpty()) {
                        EmptyHint("Say \"Create a note about project kickoff\"")
                    } else {
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            contentPadding = PaddingValues(vertical = 8.dp)
                        ) {
                            itemsIndexed(notes, key = { _, item -> item.note.id }) { idx, nwi ->
                                NumberedCard(
                                    indexNumber = idx + 1,
                                    title = nwi.note.title,
                                    subtitle = nwi.note.content,
                                    badge = nwi.note.category
                                )
                            }
                        }
                    }
                }

                ActiveTab.LISTS -> {
                    val flatItems = remember(notesWithItems) {
                        notesWithItems.filter { it.note.isChecklist }.flatMap { nwi ->
                            nwi.items.map { nwi.note.title to it }
                        }
                    }
                    if (flatItems.isEmpty()) {
                        EmptyHint("Say \"Add organic milk to my grocery list\"")
                    } else {
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(vertical = 8.dp)
                        ) {
                            itemsIndexed(flatItems, key = { _, pair -> pair.second.id }) { idx, (listTitle, item) ->
                                ChecklistRowCard(
                                    indexNumber = idx + 1,
                                    listTitle = listTitle,
                                    item = item,
                                    onToggle = { viewModel.toggleChecklistItem(item) }
                                )
                            }
                        }
                    }
                }

                ActiveTab.ALARMS -> {
                    if (reminders.isEmpty()) {
                        EmptyHint("Say \"Remind me to check the oven in 15 minutes\"")
                    } else {
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            contentPadding = PaddingValues(vertical = 8.dp)
                        ) {
                            itemsIndexed(reminders, key = { _, rem -> rem.id }) { idx, rem ->
                                ReminderCard(indexNumber = idx + 1, reminder = rem)
                            }
                        }
                    }
                }
            }

            Surface(
                color = Color(0xE6151B26),
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, Color(0xFF1E293B)),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    if (partialStt.isNotBlank()) {
                        Text(
                            text = "“$partialStt”",
                            color = Color(0xFF38BDF8),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.height(4.dp))
                    }
                    Text(
                        text = lastReply,
                        color = Color(0xFFE2E8F0),
                        fontSize = 14.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        TapToListenZone(
            voiceState = voiceState,
            onTap = { viewModel.onTapToListen() },
            modifier = Modifier
                .weight(0.30f)
                .fillMaxWidth()
                .padding(16.dp)
        )
    }
}
@Composable
private fun TapToListenZone(
    voiceState: VoiceState,
    onTap: () -> Unit,
    modifier: Modifier = Modifier
) {
    val targetColor = when (voiceState) {
        VoiceState.IDLE -> Color(0xFF162032)
        VoiceState.LISTENING -> Color(0xFF0284C7)
        VoiceState.THINKING -> Color(0xFF6D28D9)
        VoiceState.SPEAKING -> Color(0xFF059669)
    }

    val bgColor by animateColorAsState(targetValue = targetColor, label = "zoneColor")

    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = if (voiceState != VoiceState.IDLE) 1.08f else 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(650, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseScale"
    )

    val (icon, label, sublabel) = when (voiceState) {
        VoiceState.IDLE -> Triple(Icons.Default.Mic, "TAP TO SPEAK", "100% Offline • Zero-Typing")
        VoiceState.LISTENING -> Triple(Icons.Default.GraphicEq, "LISTENING...", "Tap to finish")
        VoiceState.THINKING -> Triple(Icons.Default.Psychology, "AGENT THINKING...", "Running local GGUF")
        VoiceState.SPEAKING -> Triple(Icons.AutoMirrored.Filled.VolumeUp, "SPEAKING...", "Tap to interrupt & speak")
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clip(RoundedCornerShape(28.dp))
            .background(
                Brush.verticalGradient(
                    listOf(bgColor, bgColor.copy(alpha = 0.75f))
                )
            )
            .clickable(onClick = onTap)
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(64.dp)
                    .scale(pulseScale)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.16f))
            ) {
                Icon(icon, contentDescription = label, tint = Color.White, modifier = Modifier.size(34.dp))
            }
            Spacer(Modifier.height(10.dp))
            Text(label, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            Text(sublabel, color = Color.White.copy(alpha = 0.75f), fontSize = 12.sp)
        }
    }
}

@Composable
private fun NumberedCard(indexNumber: Int, title: String, subtitle: String, badge: String) {
    Surface(
        color = Color(0xFF131924),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, Color(0xFF1E293B)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            IndexBadge(indexNumber)
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, modifier = Modifier.weight(1f))
                    Text(badge, color = Color(0xFF38BDF8), fontSize = 11.sp)
                }
                if (subtitle.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(subtitle, color = Color(0xFF94A3B8), fontSize = 14.sp)
                }
            }
        }
    }
}

@Composable
private fun ChecklistRowCard(
    indexNumber: Int,
    listTitle: String,
    item: ChecklistItemEntity,
    onToggle: () -> Unit
) {
    Surface(
        color = Color(0xFF131924),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, Color(0xFF1E293B)),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle)
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            IndexBadge(indexNumber)
            Checkbox(
                checked = item.isChecked,
                onCheckedChange = { onToggle() },
                colors = CheckboxDefaults.colors(checkedColor = Color(0xFF38BDF8))
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.text,
                    color = if (item.isChecked) Color(0xFF64748B) else Color.White,
                    textDecoration = if (item.isChecked) TextDecoration.LineThrough else TextDecoration.None,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(listTitle, color = Color(0xFF64748B), fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun ReminderCard(indexNumber: Int, reminder: ReminderEntity) {
    val timeStr = SimpleDateFormat("MMM d, h:mm a", Locale.getDefault()).format(Date(reminder.triggerAtMillis))
    Surface(
        color = Color(0xFF131924),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, Color(0xFF1E293B)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            IndexBadge(indexNumber)
            Column(modifier = Modifier.weight(1f)) {
                Text(reminder.title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Text(timeStr, color = Color(0xFF38BDF8), fontSize = 13.sp)
            }
            if (reminder.isCompleted) {
                Icon(Icons.Default.CheckCircle, contentDescription = "Done", tint = Color(0xFF10B981))
            }
        }
    }
}

@Composable
private fun IndexBadge(number: Int) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(30.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF1E293B))
    ) {
        Text("#$number", color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold, fontSize = 12.sp)
    }
}

@Composable
private fun EmptyHint(text: String) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = Color(0xFF64748B), fontSize = 14.sp)
    }
}
