package com.voxagent.ai.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxagent.ai.data.AgentProfileEntity

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentStudioSheet(
    viewModel: MainViewModel,
    onDismiss: () -> Unit
) {
    val profiles by viewModel.allProfiles.collectAsState()
    val activeProfile by viewModel.activeProfile.collectAsState()

    val ggufPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.importGgufModel(uri)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0F1520),
        contentColor = Color.White
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Agent Studio", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Button(
                    onClick = { ggufPicker.launch(arrayOf("*/*")) },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF38BDF8))
                ) {
                    Icon(Icons.Default.FolderOpen, contentDescription = null, tint = Color.Black)
                    Spacer(Modifier.width(6.dp))
                    Text("Import GGUF", color = Color.Black, fontWeight = FontWeight.Bold)
                }
            }

            // Loaded GGUF Profiles Switcher
            if (profiles.isEmpty()) {
                Text(
                    "No .gguf models imported yet. Tap 'Import GGUF' to select a local Qwen or Nemotron model.",
                    color = Color(0xFF94A3B8),
                    fontSize = 13.sp
                )
            } else {
                Text("Imported Models (Tap to Hot-Swap)", color = Color(0xFF94A3B8), fontSize = 12.sp)
                profiles.forEach { prof ->
                    val sizeMb = prof.fileSizeBytes / (1024 * 1024)
                    Surface(
                        color = if (prof.isActive) Color(0xFF1E293B) else Color(0xFF131924),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(
                            1.dp,
                            if (prof.isActive) Color(0xFF38BDF8) else Color(0xFF1E293B)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { viewModel.activateModel(prof) }
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(prof.displayName, fontWeight = FontWeight.SemiBold, color = Color.White)
                                Text("$sizeMb MB • n_ctx=${prof.contextLength}", color = Color(0xFF94A3B8), fontSize = 12.sp)
                            }
                            if (prof.isActive) {
                                Text("ACTIVE", color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
            activeProfile?.let { profile ->
                var systemPrompt by remember(profile.modelUri) { mutableStateOf(profile.systemPrompt) }
                var userWrapper by remember(profile.modelUri) { mutableStateOf(profile.userPromptWrapper) }
                var nCtx by remember(profile.modelUri) { mutableFloatStateOf(profile.contextLength.toFloat()) }
                var memoryTurns by remember(profile.modelUri) { mutableFloatStateOf(profile.memoryTurns.toFloat()) }
                var temperature by remember(profile.modelUri) { mutableFloatStateOf(profile.temperature) }
                var topP by remember(profile.modelUri) { mutableFloatStateOf(profile.topP) }
                var maxTokens by remember(profile.modelUri) { mutableFloatStateOf(profile.maxTokens.toFloat()) }
                var strictJson by remember(profile.modelUri) { mutableStateOf(profile.strictJsonMode) }

                HorizontalDivider(color = Color(0xFF1E293B))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Strict JSON Tool Agent", fontWeight = FontWeight.SemiBold)
                        Text(
                            if (strictJson) "GBNF Grammar Enforced" else "Free-Chat Assistant Mode",
                            color = Color(0xFF94A3B8),
                            fontSize = 12.sp
                        )
                    }
                    Switch(checked = strictJson, onCheckedChange = { strictJson = it })
                }

                Text("Context Limit (n_ctx): ${nCtx.toInt()}", fontSize = 13.sp, color = Color(0xFFCBD5E1))
                Slider(value = nCtx, onValueChange = { nCtx = it }, valueRange = 512f..8192f, steps = 14)

                Text(
                    text = if (memoryTurns.toInt() == 0) "Memory Window: Stateless (0 turns)"
                    else "Memory Window: ${memoryTurns.toInt()} turns in KV-cache",
                    fontSize = 13.sp,
                    color = Color(0xFFCBD5E1)
                )
                Slider(value = memoryTurns, onValueChange = { memoryTurns = it }, valueRange = 0f..10f, steps = 9)

                Text("Temperature: ${"%.2f".format(temperature)} | Top-P: ${"%.2f".format(topP)}", fontSize = 13.sp, color = Color(0xFFCBD5E1))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Slider(value = temperature, onValueChange = { temperature = it }, valueRange = 0f..1.5f, modifier = Modifier.weight(1f))
                    Slider(value = topP, onValueChange = { topP = it }, valueRange = 0.1f..1.0f, modifier = Modifier.weight(1f))
                }

                Text("Max Output Tokens: ${maxTokens.toInt()}", fontSize = 13.sp, color = Color(0xFFCBD5E1))
                Slider(value = maxTokens, onValueChange = { maxTokens = it }, valueRange = 64f..1024f, steps = 14)

                OutlinedTextField(
                    value = systemPrompt,
                    onValueChange = { systemPrompt = it },
                    label = { Text("System Prompt") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3
                )

                OutlinedTextField(
                    value = userWrapper,
                    onValueChange = { userWrapper = it },
                    label = { Text("User Wrapper ({{CURRENT_TIME}}, {{ACTIVE_SCREEN}}, {{VISIBLE_ITEMS}}, {{STT_TEXT}})") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3
                )

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = { viewModel.resetKvCache() },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("Reset KV")
                    }
                    Button(
                        onClick = {
                            viewModel.saveProfileConfig(
                                profile.copy(
                                    systemPrompt = systemPrompt,
                                    userPromptWrapper = userWrapper,
                                    contextLength = nCtx.toInt(),
                                    memoryTurns = memoryTurns.toInt(),
                                    temperature = temperature,
                                    topP = topP,
                                    maxTokens = maxTokens.toInt(),
                                    strictJsonMode = strictJson
                                )
                            )
                            onDismiss()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF38BDF8)),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Save & Apply", color = Color.Black, fontWeight = FontWeight.Bold)
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}
