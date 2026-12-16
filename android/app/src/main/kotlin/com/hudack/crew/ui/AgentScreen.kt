package com.hudack.crew.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hudack.crew.CrewOrange
import com.hudack.crew.kit.Connection
import com.hudack.crew.model.AgentRef
import com.hudack.crew.model.AppModel
import com.hudack.crew.model.ConfigModel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One agent: its terminal, key strip, message sheet, and actions. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AgentScreen(
    ref: AgentRef,
    model: AppModel,
    config: ConfigModel,
    onBack: () -> Unit,
    voiceAction: @Composable () -> Unit = {},
) {
    val host = model.host(ref.computerId)
    if (host == null) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Agent") },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                )
            }
        ) { pad ->
            Box(Modifier.fillMaxSize().padding(pad), contentAlignment = Alignment.Center) {
                Text("This computer was removed.")
            }
        }
        return
    }

    val agent = host.agent(ref.agentId)
    val controller = remember(ref) { TerminalController() }
    var controlArmed by remember(ref) { mutableStateOf(false) }
    var composing by remember(ref) { mutableStateOf(false) }
    var reviewing by remember(ref) { mutableStateOf<JsonObject?>(null) }
    var checkTerminal by remember(ref) { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    val imeVisible = WindowInsets.isImeVisible

    DisposableEffect(host, ref.agentId) {
        host.view(ref.agentId)
        onDispose { host.unview(ref.agentId) }
    }

    LaunchedEffect(agent == null, host.state) {
        if (agent == null && host.state == Connection.State.Connected) {
            onBack()
        }
    }

    val subtitle = if (agent != null) {
        val detail = agent.title.ifEmpty { host.displayPath(agent.directory) }
        "${host.name} \u00b7 $detail"
    } else {
        host.name
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = agent?.name ?: "",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = {
                        controller.hideKeyboard()
                        onBack()
                    }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Agents")
                    }
                },
                actions = {
                    voiceAction()
                    Box {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "More")
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text("Rename") },
                                onClick = {
                                    menuOpen = false
                                    newName = agent?.name ?: ""
                                    renaming = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Restart") },
                                onClick = {
                                    menuOpen = false
                                    host.restart(ref.agentId)
                                },
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text("Close", color = MaterialTheme.colorScheme.error) },
                                onClick = {
                                    menuOpen = false
                                    closing = true
                                },
                            )
                        }
                    }
                },
            )
        },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
        ) {
            val problem = host.problem
            if (problem != null) {
                WarningBanner(text = problem, action = "Try again") { host.connect() }
            } else if (agent != null && agent.error.isNotEmpty()) {
                WarningBanner(text = agent.error, action = "Restart") { host.restart(agent.id) }
            }

            TerminalView(
                host = host,
                agentId = ref.agentId,
                initialFontSizeSp = config.fontSize,
                onFontSizeChanged = { config.fontSize = it },
                controller = controller,
                controlArmed = controlArmed,
                onControlArmedChanged = { controlArmed = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )

            if (imeVisible) {
                KeyStrip(
                    controlArmed = controlArmed,
                    onToggleControl = { controlArmed = !controlArmed },
                    onKey = { key, mods -> controller.sendKey(key, mods) },
                    onMessage = {
                        controller.hideKeyboard()
                        composing = true
                    },
                    onHideKeyboard = { controller.hideKeyboard() },
                )
            } else {
                val pendingRequest = if (agent != null && host.state == Connection.State.Connected && agent.needsYou) {
                    val req = (agent.observation as? JsonObject)?.get("request") as? JsonObject
                    val token = (req?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
                    if (token.isNotEmpty()) req else null
                } else {
                    null
                }
                HorizontalDivider()
                Surface(
                    tonalElevation = 2.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding(),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        if (pendingRequest != null) {
                            TextButton(onClick = { reviewing = pendingRequest }) {
                                Text("Review", color = CrewOrange, fontWeight = FontWeight.SemiBold)
                            }
                        }
                        TextButton(onClick = { controller.focusKeyboard() }) {
                            Icon(Icons.Default.Keyboard, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Type")
                        }
                        TextButton(onClick = { composing = true }) {
                            Icon(Icons.Default.Mic, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Message")
                        }
                    }
                }
            }
        }
    }

    reviewing?.let { prompt ->
        val question = (prompt["question"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.ifEmpty { "Review" } ?: "Review"
        val reqId = (prompt["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
        val choices = (prompt["choices"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
        AlertDialog(
            onDismissRequest = { reviewing = null },
            title = { Text(question) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (option in choices) {
                        val label = (option["label"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                        val choice = (option["choice"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                        OutlinedButton(
                            onClick = {
                                reviewing = null
                                host.connection.answer(ref.agentId, reqId, choice) { ok ->
                                    if (!ok) checkTerminal = true
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(label)
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { reviewing = null }) { Text("Cancel") }
            },
        )
    }

    if (checkTerminal) {
        AlertDialog(
            onDismissRequest = { checkTerminal = false },
            title = { Text("Check the terminal before trying again") },
            text = { Text("Crew couldn\u2019t verify that this answer was submitted.") },
            confirmButton = {
                TextButton(onClick = { checkTerminal = false }) { Text("OK") }
            },
        )
    }

    if (composing) {
        MessageSheet(
            host = host,
            agentId = ref.agentId,
            onDismiss = { composing = false },
        )
    }

    if (renaming) {
        AlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text("Rename") },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text("Name") },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        host.rename(ref.agentId, newName.trim())
                        renaming = false
                    },
                    enabled = newName.isNotBlank(),
                ) { Text("Rename") }
            },
            dismissButton = {
                TextButton(onClick = { renaming = false }) { Text("Cancel") }
            },
        )
    }

    if (closing) {
        AlertDialog(
            onDismissRequest = { closing = false },
            title = { Text("Close ${agent?.name ?: ""}?") },
            text = { Text("This stops the agent and forgets it.") },
            confirmButton = {
                TextButton(onClick = {
                    closing = false
                    host.close(ref.agentId)
                }) {
                    Text("Close", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { closing = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun WarningBanner(text: String, action: String, onAction: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .background(CrewOrange.copy(alpha = 0.16f))
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        TextButton(onClick = onAction) {
            Text(action, fontWeight = FontWeight.SemiBold)
        }
    }
}
