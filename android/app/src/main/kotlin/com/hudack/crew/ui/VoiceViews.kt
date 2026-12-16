package com.hudack.crew.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hudack.crew.CrewGreen
import com.hudack.crew.CrewOrange
import com.hudack.crew.CrewRed
import com.hudack.crew.kit.Agent
import com.hudack.crew.kit.voice.GeminiLive
import com.hudack.crew.kit.voice.VoiceAgent
import com.hudack.crew.kit.voice.VoiceLine
import com.hudack.crew.kit.voice.VoiceState
import com.hudack.crew.model.AppModel
import com.hudack.crew.model.ConfigModel
import com.hudack.crew.model.StreamModel
import com.hudack.crew.voice.GeminiKeyStore
import com.hudack.crew.voice.VoiceModel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private val VoiceState.label: String
    get() = when (this) {
        VoiceState.Off -> "Voice is off"
        VoiceState.Connecting -> "Connecting\u2026"
        VoiceState.Listening -> "Listening"
        VoiceState.Speaking -> "Speaking"
        VoiceState.Thinking -> "Thinking"
        is VoiceState.Error -> reason
    }

private val VoiceState.icon: ImageVector
    get() = when (this) {
        VoiceState.Off, VoiceState.Listening -> Icons.Default.GraphicEq
        VoiceState.Connecting -> Icons.Default.MoreHoriz
        VoiceState.Speaking -> Icons.AutoMirrored.Filled.VolumeUp
        VoiceState.Thinking -> Icons.Default.AutoAwesome
        is VoiceState.Error -> Icons.Default.Warning
    }

/**
 * Toolbar Supervisor button: tap opens the Supervisor chat (typed or voice).
 * Long-press jumps straight into toggling voice or opening Supervisor settings.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun VoiceButton(voice: VoiceModel) {
    var menuOpen by remember { mutableStateOf(false) }

    Box {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(24.dp))
                .combinedClickable(
                    onClick = { voice.showingTranscript = true },
                    onLongClick = { menuOpen = true },
                ),
        ) {
            Icon(
                imageVector = if (voice.voiceOn) Icons.Default.GraphicEq else Icons.AutoMirrored.Filled.Chat,
                contentDescription = "Supervisor",
                tint = if (voice.voiceOn) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            DropdownMenuItem(
                text = { Text(if (voice.voiceOn) "Turn voice off" else "Turn voice on") },
                leadingIcon = { Icon(Icons.Default.GraphicEq, contentDescription = null) },
                onClick = {
                    menuOpen = false
                    voice.toggle()
                },
            )
            DropdownMenuItem(
                text = { Text("Supervisor settings") },
                leadingIcon = { Icon(Icons.Default.Settings, contentDescription = null) },
                onClick = {
                    menuOpen = false
                    voice.openSettings()
                },
            )
        }
    }
}

/** Persistent bottom bar while voice is on or there's a Supervisor error. */
@Composable
fun VoiceBar(voice: VoiceModel, modifier: Modifier = Modifier) {
    val isError = voice.state is VoiceState.Error
    if (!voice.voiceOn && !isError) return

    val iconTint = when (voice.state) {
        VoiceState.Off, VoiceState.Connecting -> MaterialTheme.colorScheme.onSurfaceVariant
        VoiceState.Listening, VoiceState.Thinking, VoiceState.Speaking -> MaterialTheme.colorScheme.primary
        is VoiceState.Error -> CrewOrange
    }

    Surface(
        tonalElevation = 6.dp,
        shadowElevation = 6.dp,
        shape = RoundedCornerShape(18.dp),
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        ) {
            Icon(
                imageVector = voice.state.icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(24.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clickable { voice.showingTranscript = true },
            ) {
                Text(
                    text = if (voice.muted && voice.voiceOn) "Muted" else voice.state.label,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                voice.transcript.lastOrNull { it.role != VoiceLine.Role.ACTION }?.let { last ->
                    Text(
                        text = last.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (voice.voiceOn && voice.diagnostics.isNotEmpty()) {
                    Text(
                        text = voice.diagnostics,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (voice.voiceOn) {
                IconButton(onClick = { voice.toggleMute() }) {
                    Icon(
                        imageVector = if (voice.muted) Icons.Default.MicOff else Icons.Default.Mic,
                        contentDescription = if (voice.muted) "Unmute" else "Mute",
                        tint = if (voice.muted) CrewOrange else MaterialTheme.colorScheme.onSurface,
                    )
                }
            } else {
                TextButton(onClick = { voice.openSettings() }) { Text("Settings") }
            }
            IconButton(onClick = { voice.showingTranscript = true }) {
                Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = "Supervisor")
            }
            IconButton(onClick = { voice.stop() }) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = if (voice.voiceOn) "Stop voice" else "Dismiss",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private sealed class StreamRow(val id: String, val at: Double) {
    class Line(val line: VoiceLine) : StreamRow(line.key ?: "line-${line.id}", line.at)
    class Event(val entry: JsonObject) : StreamRow(entry["key"].str(), entry["at"].num())
    class Decision(val entry: JsonObject) : StreamRow(entry["key"].str(), entry["at"].num())
}

/**
 * One conversation with the Supervisor: typed messages with `@mentions`, live voice,
 * agent events, and interactive decision cards. Matches iOS TranscriptView.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TranscriptSheet(voice: VoiceModel, onDismiss: () -> Unit) {
    val listState = rememberLazyListState()
    var draft by remember { mutableStateOf("") }
    var menuOpen by remember { mutableStateOf(false) }
    var confirmingClear by remember { mutableStateOf(false) }

    DisposableEffect(voice) {
        voice.warmUp()
        onDispose { voice.panelClosed() }
    }

    val rows = remember(voice.transcript, voice.stream.entries) {
        val said = voice.transcript.map { StreamRow.Line(it) }
        val happened = voice.stream.entries.mapNotNull { entry ->
            when (entry["kind"].str()) {
                "event" -> StreamRow.Event(entry)
                "decision" -> StreamRow.Decision(entry)
                else -> null
            }
        }
        (said + happened).withIndex()
            .sortedWith(compareBy<IndexedValue<StreamRow>> { it.value.at }.thenBy { it.index })
            .map { it.value }
    }

    val waiting = remember(voice.stream.entries) {
        voice.stream.entries.count { it["kind"].str() == "decision" && it["state"].str() == "open" }
    }

    val showThinking = voice.stream.supervisorState == "thinking" ||
        voice.state == VoiceState.Connecting ||
        (voice.state == VoiceState.Thinking && voice.transcript.lastOrNull()?.role != VoiceLine.Role.SUPERVISOR)

    LaunchedEffect(rows.size, voice.transcript.lastOrNull()?.text, showThinking) {
        val count = listState.layoutInfo.totalItemsCount
        if (count > 0) {
            listState.animateScrollToItem(count - 1)
        }
    }

    val activeMentionStart = remember(draft) { findActiveMentionStart(draft) }
    val mentionSuggestions = remember(draft, activeMentionStart, voice.agents) {
        if (activeMentionStart == null) {
            emptyList()
        } else {
            val query = draft.substring(activeMentionStart + 1).lowercase()
            if (query.isEmpty()) {
                voice.agents
            } else {
                voice.agents.filter {
                    it.name.lowercase().contains(query) || it.computer.lowercase().contains(query)
                }
            }
        }
    }
    val multipleComputers = remember(voice.agents) { voice.agents.map { it.computer }.distinct().size > 1 }
    val canSend = draft.trim().isNotEmpty()

    fun sendDraft() {
        val text = draft.trim()
        if (text.isEmpty()) return
        draft = ""
        voice.send(text)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .height(620.dp)
                .imePadding(),
        ) {
            // Header bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) { Text("Done") }
                Text(
                    text = "Supervisor",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { voice.toggle() }) {
                    Icon(
                        imageVector = Icons.Default.GraphicEq,
                        contentDescription = if (voice.voiceOn) "Turn voice off" else "Turn voice on",
                        tint = if (voice.voiceOn) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    )
                }
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "More")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        if (voice.isOn) {
                            DropdownMenuItem(
                                text = { Text("End conversation") },
                                leadingIcon = { Icon(Icons.Default.StopCircle, contentDescription = null) },
                                onClick = {
                                    menuOpen = false
                                    voice.stop()
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Clear history", color = MaterialTheme.colorScheme.error) },
                            leadingIcon = {
                                Icon(Icons.Default.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                            },
                            onClick = {
                                menuOpen = false
                                confirmingClear = true
                            },
                        )
                    }
                }
                IconButton(onClick = { voice.openSettings() }) {
                    Icon(Icons.Default.Settings, contentDescription = "Supervisor settings")
                }
            }
            HorizontalDivider()

            // Unified stream list
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                if (voice.stream.place != StreamModel.Place.CONNECTED) {
                    item(key = "stream-banner") {
                        Text(
                            text = if (voice.stream.place == StreamModel.Place.OLD) {
                                "History is kept on ${voice.stream.computerName}, whose crewd is too old to keep it. Update it to see the same history everywhere."
                            } else {
                                "History is kept on ${voice.stream.computerName}, which isn't connected. What's new is saved here until it's back."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (waiting > 0) {
                    item(key = "waiting-banner") {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                Icons.Default.Error,
                                contentDescription = null,
                                tint = CrewOrange,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = if (waiting == 1) "1 waiting for you" else "$waiting waiting for you",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = CrewOrange,
                            )
                        }
                    }
                }

                if (rows.isEmpty()) {
                    item(key = "empty-hint") {
                        Text(
                            text = "Ask what everyone is doing, tell an agent what to do, or answer one that's waiting. " +
                                "Type @ to mention an agent, or tap the waveform to talk. " +
                                "Agents finishing, needing you or failing show up here too.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }

                items(rows, key = { it.id }) { row ->
                    when (row) {
                        is StreamRow.Line -> TranscriptRow(row.line)
                        is StreamRow.Event -> EventRow(voice = voice, entry = row.entry)
                        is StreamRow.Decision -> DecisionRow(voice = voice, entry = row.entry)
                    }
                }

                if (showThinking) {
                    item(key = "supervisor-thinking") {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            Text(
                                text = if (voice.state == VoiceState.Connecting) "Connecting\u2026" else "Thinking\u2026",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // Bottom composer
            Surface(tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (voice.voiceOn || voice.state is VoiceState.Error) {
                        VoiceBar(voice = voice, modifier = Modifier.padding(top = 4.dp))
                    }

                    if (mentionSuggestions.isNotEmpty()) {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(mentionSuggestions, key = { it.id }) { agent ->
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    modifier = Modifier.clickable {
                                        if (activeMentionStart != null) {
                                            draft = draft.substring(0, activeMentionStart) + "@${agent.name} "
                                        }
                                    },
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    ) {
                                        Text(
                                            text = "@${agent.name}",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Medium,
                                        )
                                        if (multipleComputers) {
                                            Text(
                                                text = "\u00b7 ${agent.computer}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider()
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        OutlinedTextField(
                            value = draft,
                            onValueChange = { draft = it },
                            placeholder = { Text("Message the Supervisor, @ for an agent") },
                            maxLines = 4,
                            shape = RoundedCornerShape(18.dp),
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.Sentences,
                                imeAction = ImeAction.Send,
                            ),
                            keyboardActions = KeyboardActions(onSend = { sendDraft() }),
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = ::sendDraft,
                            enabled = canSend,
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Send,
                                contentDescription = "Send",
                                tint = if (canSend) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    if (confirmingClear) {
        AlertDialog(
            onDismissRequest = { confirmingClear = false },
            title = { Text("Clear the Supervisor's history on every device?") },
            confirmButton = {
                TextButton(onClick = {
                    confirmingClear = false
                    voice.clearTranscript()
                }) {
                    Text("Clear history", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmingClear = false }) { Text("Cancel") }
            },
        )
    }
}

private fun findActiveMentionStart(draft: String): Int? {
    val at = draft.lastIndexOf('@')
    if (at < 0) return null
    if (at > 0 && draft[at - 1].isLetterOrDigit()) return null
    val after = draft.substring(at + 1)
    if (after.any { it.isWhitespace() }) return null
    return at
}

@Composable
private fun TagBadge(label: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(0.75.dp, color.copy(alpha = 0.32f)),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = color,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun TranscriptRow(line: VoiceLine) {
    when (line.role) {
        VoiceLine.Role.YOU -> {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.24f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "You",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.weight(1f))
                        if (line.at > 0.0) {
                            Text(
                                text = formatClock(line.at),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    MarkdownView(text = line.text, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        VoiceLine.Role.SUPERVISOR -> {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "Supervisor",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.weight(1f))
                    if (line.at > 0.0) {
                        Text(
                            text = formatClock(line.at),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                MarkdownView(text = line.text, style = MaterialTheme.typography.bodyMedium)
            }
        }
        VoiceLine.Role.ACTION -> {
            Surface(
                shape = RoundedCornerShape(9.dp),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f),
                border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowForward,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = line.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (line.at > 0.0) {
                        Text(
                            text = formatClock(line.at),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        )
                    }
                }
            }
        }
        VoiceLine.Role.NOTICE -> {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    Icons.Default.Notifications,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = line.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (line.at > 0.0) {
                    Text(
                        text = formatClock(line.at),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    )
                }
            }
        }
    }
}

@Composable
private fun EventRow(voice: VoiceModel, entry: JsonObject) {
    val event = entry["event"].str()
    val agent = entry["agent"].str()
    val computer = entry["computer"].str()
    val detail = entry["detail"].str()
    val tone = when (event) {
        "failed" -> CrewRed
        "needsYou" -> CrewOrange
        else -> CrewGreen
    }
    val badge = when (event) {
        "failed" -> "Failed"
        "needsYou" -> "Needs you"
        else -> "Finished"
    }

    Surface(
        shape = RoundedCornerShape(11.dp),
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f),
        border = BorderStroke(
            1.dp,
            if (event == "finished") MaterialTheme.colorScheme.outlineVariant else tone.copy(alpha = 0.42f),
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .fillMaxHeight()
                    .background(tone),
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 10.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(tone),
                    )
                    Text(
                        text = if (computer.isEmpty()) agent else "$agent \u00b7 $computer",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TagBadge(label = badge, color = tone)
                    Text(
                        text = formatClock(entry["at"].numOrNull()),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (event != "finished" && voice.stream.canAnswer(entry)) {
                        OutlinedButton(
                            onClick = {
                                voice.stream.show(entry)
                                voice.showingTranscript = false
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.height(26.dp),
                        ) {
                            Text("Show", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                if (detail.isNotEmpty()) {
                    MarkdownView(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        inlineOnly = true,
                        maxLines = 3,
                    )
                }
            }
        }
    }
}

@Composable
private fun DecisionRow(voice: VoiceModel, entry: JsonObject) {
    val item = entry["item"] as? JsonObject ?: JsonObject(emptyMap())
    val state = entry["state"].str()
    val isMessage = item["kind"].str() == "message"
    val isAction = item["kind"].str() == "action"
    val isQuestion = !isMessage && !isAction
    val reason = item["reason"].str()
    val isOpen = state == "open"
    val tone = when {
        !isOpen -> MaterialTheme.colorScheme.onSurfaceVariant
        reason == "destructive" -> CrewRed
        else -> CrewOrange
    }

    if (isOpen || state == "queued") {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f),
            border = BorderStroke(
                1.dp,
                if (isOpen) tone.copy(alpha = 0.55f) else MaterialTheme.colorScheme.outlineVariant,
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .fillMaxHeight()
                        .background(tone),
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(9.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        TagBadge(
                            label = when {
                                isMessage -> "Message"
                                isAction -> "Confirm"
                                else -> "Prompt"
                            },
                            color = tone,
                        )
                        Text(
                            text = when {
                                isMessage -> routeLabel(item)
                                isAction -> "Supervisor asks to confirm"
                                else -> "${item["agent"].str()} asks"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = formatClock(entry["at"].numOrNull()),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (isQuestion && voice.stream.canAnswer(item)) {
                            OutlinedButton(
                                onClick = {
                                    voice.stream.show(item)
                                    voice.showingTranscript = false
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                modifier = Modifier.height(26.dp),
                            ) {
                                Text("Show", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }

                    if (isOpen) {
                        reasonWarning(isMessage, isAction, reason, item)?.let { warning ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = tone.copy(alpha = 0.12f),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                ) {
                                    Icon(
                                        Icons.Default.Warning,
                                        contentDescription = null,
                                        tint = tone,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Text(
                                        text = warning,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium,
                                        color = tone,
                                    )
                                }
                            }
                        }
                    }

                    val bodyText = when {
                        isMessage -> item["text"].str()
                        isAction -> item["summary"].str()
                        else -> item["question"].str()
                    }
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        MarkdownView(
                            text = bodyText,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(10.dp),
                        )
                    }

                    if (state == "queued") {
                        Text(
                            text = "Approved. Waiting until ${item["to"].str().ifEmpty { "it" }} is idle.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    val canAct = if (isAction) {
                        voice.stream.place == StreamModel.Place.CONNECTED || voice.stream.canAnswer(item)
                    } else {
                        voice.stream.canAnswer(item)
                    }

                    if (canAct) {
                        when {
                            isMessage -> {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (isOpen) {
                                        Button(onClick = { voice.stream.approve(entry, ok = true) }) { Text("Send") }
                                    }
                                    OutlinedButton(onClick = { voice.stream.approve(entry, ok = false) }) {
                                        Text(if (isOpen) "Decline" else "Cancel")
                                    }
                                }
                            }
                            isAction -> {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = { voice.stream.approveAction(entry, ok = true) }) { Text("Approve") }
                                    OutlinedButton(onClick = { voice.stream.approveAction(entry, ok = false) }) { Text("Decline") }
                                }
                            }
                            else -> {
                                // Vertical stacked full-width wrapped options so long prompt labels never truncate.
                                val choices = (item["choices"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    choices.forEachIndexed { idx, choice ->
                                        val isPrimary = idx == 0
                                        Surface(
                                            shape = RoundedCornerShape(9.dp),
                                            color = if (isPrimary) {
                                                MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
                                            } else {
                                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f)
                                            },
                                            border = BorderStroke(
                                                1.dp,
                                                if (isPrimary) {
                                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                                                } else {
                                                    MaterialTheme.colorScheme.outlineVariant
                                                },
                                            ),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable { voice.stream.answer(entry, choice) },
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.Top,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                            ) {
                                                Box(
                                                    contentAlignment = Alignment.Center,
                                                    modifier = Modifier
                                                        .size(20.dp)
                                                        .clip(RoundedCornerShape(5.dp))
                                                        .background(
                                                            if (isPrimary) {
                                                                MaterialTheme.colorScheme.primary
                                                            } else {
                                                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)
                                                            }
                                                        ),
                                                ) {
                                                    Text(
                                                        text = choice["choice"].str().ifEmpty { "${idx + 1}" },
                                                        style = MaterialTheme.typography.labelSmall.copy(
                                                            fontFamily = FontFamily.Monospace,
                                                            fontWeight = FontWeight.SemiBold,
                                                        ),
                                                        color = if (isPrimary) {
                                                            MaterialTheme.colorScheme.onPrimary
                                                        } else {
                                                            MaterialTheme.colorScheme.onSurfaceVariant
                                                        },
                                                    )
                                                }
                                                Text(
                                                    text = choice["label"].str(),
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = if (isPrimary) FontWeight.Medium else FontWeight.Normal,
                                                    modifier = Modifier.weight(1f),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        Text(
                            text = "Answer it from a computer, or connect to ${item["computer"].str().ifEmpty { "its computer" }}.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    } else {
        val what = when {
            isMessage -> routeLabel(item)
            isAction -> item["summary"].str()
            else -> ""
        }
        val negative = state in setOf("declined", "cancelled", "failed")
        val positive = state in setOf("approved", "delivered", "answered")
        val summaryText = when {
            isAction -> when (state) {
                "approved" -> "Approved: $what"
                "declined" -> "Declined: $what"
                "failed" -> "Failed: $what (${entry["detail"].str()})"
                else -> "$what: no longer waiting"
            }
            state == "declined" -> "Declined $what"
            state == "cancelled" -> "Cancelled $what"
            state == "delivered" -> "Delivered $what"
            state == "answered" -> "Answered \u201c${entry["detail"].str()}\u201d to ${item["agent"].str()}"
            isMessage -> "$what: no longer waiting"
            else -> "${item["agent"].str()}'s question was answered elsewhere"
        }
        Surface(
            shape = RoundedCornerShape(9.dp),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f),
            border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Icon(
                    imageVector = if (negative) Icons.Default.Close else Icons.Default.Check,
                    contentDescription = null,
                    tint = when {
                        state == "failed" -> CrewRed
                        positive -> CrewGreen
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = summaryText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = formatClock(entry["ended"].numOrNull()),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                )
            }
        }
    }
}

private fun routeLabel(item: JsonObject): String =
    "${item["from"].str()} \u2192 ${item["to"].str()}"

private fun reasonWarning(isMessage: Boolean, isAction: Boolean, reason: String, item: JsonObject): String? {
    if (isMessage) {
        return when (reason) {
            "many" -> "${item["from"].str().ifEmpty { "This agent" }} has sent a lot of messages lately."
            "destructive" -> "This message looks destructive."
            "unprompted" -> "${item["to"].str().ifEmpty { "This agent" }} runs without permission prompts."
            else -> null
        }
    }
    if (isAction) {
        return when (reason) {
            "running" -> "This agent is currently running."
            "busy" -> "This agent is currently busy."
            "unprompted" -> "This agent will run without permission prompts."
            else -> null
        }
    }
    return null
}

private fun formatClock(ms: Double?): String {
    if (ms == null || ms <= 0.0) return ""
    return DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(ms.toLong()))
}

/** Supervisor settings: history host, headless CLI agent, Gemini key, voice/language/font size. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceSettingsScreen(
    app: AppModel,
    config: ConfigModel,
    voice: VoiceModel,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    var keyInput by remember { mutableStateOf("") }
    var replacing by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    var confirmingClear by remember { mutableStateOf(false) }

    var primaryMenuOpen by remember { mutableStateOf(false) }
    var agentMenuOpen by remember { mutableStateOf(false) }
    var voiceMenuOpen by remember { mutableStateOf(false) }
    var langMenuOpen by remember { mutableStateOf(false) }
    var modelInput by remember(config.supervisorModel) { mutableStateOf(config.supervisorModel) }

    val sortedLanguages = remember {
        GeminiLive.LANGUAGES.sortedBy { localizedLanguageName(it).lowercase() }
    }

    fun saveKey() {
        if (GeminiKeyStore.clean(keyInput).isEmpty()) return
        val ok = voice.saveKey(keyInput)
        saveFailed = !ok
        if (ok) {
            keyInput = ""
            replacing = false
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Supervisor settings") },
                navigationIcon = {
                    IconButton(onClick = onDone) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    TextButton(onClick = onDone) { Text("Done") }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // History section
            Text("History", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Box {
                val primaryLabel = if (config.supervisorPrimary.isEmpty()) {
                    "The first computer"
                } else {
                    app.computers.firstOrNull { it.id == config.supervisorPrimary }?.name ?: "The first computer"
                }
                OutlinedCard(onClick = { primaryMenuOpen = true }, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column {
                            Text("Kept on", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(primaryLabel, style = MaterialTheme.typography.bodyLarge)
                        }
                        Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                    }
                }
                DropdownMenu(expanded = primaryMenuOpen, onDismissRequest = { primaryMenuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text("The first computer") },
                        onClick = {
                            config.supervisorPrimary = ""
                            voice.stream.checkPrimary()
                            primaryMenuOpen = false
                        },
                    )
                    for (comp in app.computers) {
                        DropdownMenuItem(
                            text = { Text(comp.name) },
                            onClick = {
                                config.supervisorPrimary = comp.id
                                voice.stream.checkPrimary()
                                primaryMenuOpen = false
                            },
                        )
                    }
                }
            }
            OutlinedButton(
                onClick = { confirmingClear = true },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Clear history\u2026", color = MaterialTheme.colorScheme.error)
            }
            Text(
                text = when (voice.stream.place) {
                    StreamModel.Place.CONNECTED ->
                        "Every phone and window shows the same Supervisor history, kept on ${voice.stream.computerName}. Pick a computer that's always on."
                    StreamModel.Place.OLD ->
                        "${voice.stream.computerName}'s crewd is too old to keep history. Update Crew there."
                    StreamModel.Place.OFFLINE ->
                        "${voice.stream.computerName} isn't connected. What's new is saved on this phone until it's back."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // Agent section (Headless Supervisor CLI)
            Text("Agent", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Box {
                OutlinedCard(onClick = { agentMenuOpen = true }, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column {
                            Text("Runs with", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(Agent.displayName(config.supervisorAgent), style = MaterialTheme.typography.bodyLarge)
                        }
                        Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                    }
                }
                DropdownMenu(expanded = agentMenuOpen, onDismissRequest = { agentMenuOpen = false }) {
                    for (kind in Agent.KINDS) {
                        DropdownMenuItem(
                            text = { Text(Agent.displayName(kind)) },
                            onClick = {
                                config.supervisorAgent = kind
                                voice.stream.syncSupervisorConfig()
                                agentMenuOpen = false
                            },
                        )
                    }
                }
            }
            OutlinedTextField(
                value = modelInput,
                onValueChange = {
                    modelInput = it
                    config.supervisorModel = it
                    voice.stream.syncSupervisorConfig()
                },
                label = { Text("Model (optional)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            val supState = voice.stream.supervisorState
            Text(
                text = when (supState) {
                    "error" -> voice.stream.supervisorError.ifEmpty { "The Supervisor ran into an error." }
                    "thinking" -> "Supervisor is thinking on ${voice.stream.computerName}\u2026"
                    "old" -> "${voice.stream.computerName}'s crewd is too old to run the headless Supervisor. Update Crew there."
                    "offline" -> "${voice.stream.computerName} isn't connected."
                    else -> "Runs headlessly on ${voice.stream.computerName} using your installed CLI and sign-in, restricted to Crew's fleet tools."
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (supState == "error") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // API Key section
            Text("Gemini API key", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (voice.hasKey && !replacing) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Saved key", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(voice.keyHint ?: "", fontFamily = FontFamily.Monospace)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { replacing = true }, modifier = Modifier.weight(1f)) {
                                Text("Replace key")
                            }
                            OutlinedButton(onClick = { voice.removeKey() }) {
                                Text("Remove", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    } else {
                        OutlinedTextField(
                            value = keyInput,
                            onValueChange = { keyInput = it; saveFailed = false },
                            label = { Text("Paste your API key") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                                imeAction = ImeAction.Done,
                            ),
                            keyboardActions = KeyboardActions(onDone = { saveKey() }),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    val pasted = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                                    if (!pasted.isNullOrEmpty()) keyInput = GeminiKeyStore.clean(pasted)
                                },
                            ) {
                                Icon(Icons.Default.ContentPaste, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Paste")
                            }
                            Button(
                                onClick = ::saveKey,
                                enabled = GeminiKeyStore.clean(keyInput).isNotEmpty(),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Save key")
                            }
                        }
                    }
                }
            }
            if (saveFailed) {
                Text(
                    text = "Android Keystore didn't save the key. Try again.",
                    color = CrewOrange,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text(
                text = "Voice uses Google's Gemini Live with your own key, so the conversation is between this phone and Google. " +
                    "Make a key at aistudio.google.com/apikey, keep it in your password manager, and paste it here. " +
                    "It's encrypted in Android Keystore and never leaves this phone except to Google.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // Voice, Language & Terminal text size (backed by ConfigModel + synced)
            Text("Voice & display", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Box {
                OutlinedCard(onClick = { voiceMenuOpen = true }, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column {
                            Text("Voice", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(config.voiceName, style = MaterialTheme.typography.bodyLarge)
                        }
                        Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                    }
                }
                DropdownMenu(expanded = voiceMenuOpen, onDismissRequest = { voiceMenuOpen = false }) {
                    for (name in GeminiLive.VOICES) {
                        DropdownMenuItem(
                            text = { Text(name) },
                            onClick = {
                                config.voiceName = name
                                voiceMenuOpen = false
                            },
                        )
                    }
                }
            }

            Box {
                OutlinedCard(onClick = { langMenuOpen = true }, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Language", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                text = if (config.voiceLanguage.isEmpty()) {
                                    "Automatic: ${localizedLanguageName(GeminiLive.language().first)}"
                                } else {
                                    localizedLanguageName(config.voiceLanguage)
                                },
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                        Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                    }
                }
                DropdownMenu(expanded = langMenuOpen, onDismissRequest = { langMenuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text("Automatic: ${localizedLanguageName(GeminiLive.language().first)}") },
                        onClick = {
                            config.voiceLanguage = ""
                            langMenuOpen = false
                        },
                    )
                    for (code in sortedLanguages) {
                        DropdownMenuItem(
                            text = { Text(localizedLanguageName(code)) },
                            onClick = {
                                config.voiceLanguage = code
                                langMenuOpen = false
                            },
                        )
                    }
                }
            }

            OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                val pt = config.fontSize.roundToInt()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text("Terminal text size", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("$pt pt", style = MaterialTheme.typography.bodyLarge)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { config.fontSize = (pt - 1).toFloat() },
                            enabled = pt > 8,
                        ) {
                            Icon(Icons.Default.Remove, contentDescription = "Decrease text size")
                        }
                        IconButton(
                            onClick = { config.fontSize = (pt + 1).toFloat() },
                            enabled = pt < 22,
                        ) {
                            Icon(Icons.Default.Add, contentDescription = "Increase text size")
                        }
                    }
                }
            }

            Text(
                text = "Settings are stored in flat config files and synced with your Crew hub, so any agent can view or edit them.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // How it works
            Text("How it works", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    HowItWorksRow(
                        Icons.Default.GraphicEq,
                        "Tap the waveform in the top bar and talk: \u201cWhat's everyone doing?\u201d, \u201cTell crew to run the tests\u201d, \u201cApprove it\u201d.",
                    )
                    HowItWorksRow(
                        Icons.Default.VerifiedUser,
                        "It tells you when an agent needs you or finishes. Before anything that deletes, force-pushes or overwrites, it reads it back and waits for a yes.",
                    )
                    HowItWorksRow(
                        Icons.Default.Headphones,
                        "It keeps going with the phone locked and earbuds in. Stop it from the bar at the bottom or the notification.",
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }

    if (confirmingClear) {
        AlertDialog(
            onDismissRequest = { confirmingClear = false },
            title = { Text("Clear the Supervisor's history on every device?") },
            confirmButton = {
                TextButton(onClick = {
                    confirmingClear = false
                    voice.clearTranscript()
                }) {
                    Text("Clear history", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmingClear = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun HowItWorksRow(icon: ImageVector, text: String) {
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(20.dp),
        )
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

private fun localizedLanguageName(code: String): String {
    val locale = Locale.forLanguageTag(code)
    val display = locale.getDisplayName(Locale.getDefault())
    return display.ifEmpty { code }
}

private fun JsonElement?.str(): String = (this as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
private fun JsonElement?.numOrNull(): Double? = (this as? JsonPrimitive)?.doubleOrNull
private fun JsonElement?.num(): Double = numOrNull() ?: 0.0
