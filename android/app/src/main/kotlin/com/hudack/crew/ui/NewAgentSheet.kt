package com.hudack.crew.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.hudack.crew.kit.Agent
import com.hudack.crew.kit.CreateProblem
import com.hudack.crew.model.AgentRef
import com.hudack.crew.model.AppModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Starts a new agent in a folder on a connected computer. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewAgentSheet(
    model: AppModel,
    onDismiss: () -> Unit,
    onCreated: (AgentRef) -> Unit,
) {
    val connected = model.connectedHosts
    var computerId by remember {
        mutableStateOf(
            connected.firstOrNull { it.computer.id == model.store.lastComputer }?.computer?.id
                ?: connected.firstOrNull()?.computer?.id
        )
    }
    var agentKind by remember { mutableStateOf(model.store.lastAgent) }
    var folder by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var skipPermissions by remember { mutableStateOf(false) }
    var suggestions by remember { mutableStateOf<List<String>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf(false) }

    var computerMenuOpen by remember { mutableStateOf(false) }
    var agentMenuOpen by remember { mutableStateOf(false) }

    val host = computerId?.let { model.host(it) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(computerId, folder) {
        val h = host ?: return@LaunchedEffect
        if (folder.isEmpty()) {
            suggestions = h.recent.map(h::displayPath)
        } else {
            delay(150)
            suggestions = h.complete(folder).take(8)
        }
    }

    fun startCreate() {
        val h = host ?: return
        if (creating) return
        creating = true
        error = null
        scope.launch {
            val result = h.create(
                agent = agentKind,
                directory = folder,
                name = name.trim(),
                skipPermissions = skipPermissions,
            )
            creating = false
            result.fold(
                onSuccess = { id ->
                    model.store.lastAgent = agentKind
                    model.store.lastComputer = h.computer.id
                    onDismiss()
                    onCreated(AgentRef(h.computer.id, id))
                },
                onFailure = { err ->
                    error = (err as? CreateProblem)?.message ?: err.message ?: "Couldn't create agent."
                },
            )
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) { Text("Cancel") }
                Text("New agent", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                TextButton(onClick = ::startCreate, enabled = host != null && !creating) {
                    Text(if (creating) "Starting\u2026" else "Start")
                }
            }

            // Computer picker
            Box {
                OutlinedCard(
                    onClick = { computerMenuOpen = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column {
                            Text("Computer", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(host?.name ?: "None connected", style = MaterialTheme.typography.bodyLarge)
                        }
                        Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                    }
                }
                DropdownMenu(expanded = computerMenuOpen, onDismissRequest = { computerMenuOpen = false }) {
                    for (h in connected) {
                        DropdownMenuItem(
                            text = { Text(h.name) },
                            onClick = {
                                computerId = h.computer.id
                                computerMenuOpen = false
                            },
                        )
                    }
                }
            }

            // Agent picker
            Box {
                OutlinedCard(
                    onClick = { agentMenuOpen = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column {
                            Text("Agent", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(Agent.displayName(agentKind), style = MaterialTheme.typography.bodyLarge)
                        }
                        Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                    }
                }
                DropdownMenu(expanded = agentMenuOpen, onDismissRequest = { agentMenuOpen = false }) {
                    for (kind in Agent.KINDS) {
                        DropdownMenuItem(
                            text = { Text(Agent.displayName(kind)) },
                            onClick = {
                                agentKind = kind
                                agentMenuOpen = false
                            },
                        )
                    }
                }
            }

            // Folder field + suggestions
            OutlinedTextField(
                value = folder,
                onValueChange = { folder = it; error = null },
                label = { Text("Folder") },
                placeholder = { Text("~/src/project", fontFamily = FontFamily.Monospace) },
                singleLine = true,
                isError = error != null,
                supportingText = {
                    if (error != null) {
                        Text(error!!, color = MaterialTheme.colorScheme.error)
                    } else {
                        Text("Empty is the home folder.")
                    }
                },
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { startCreate() }),
                modifier = Modifier.fillMaxWidth(),
            )

            if (suggestions.isNotEmpty()) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column {
                        suggestions.forEachIndexed { idx, path ->
                            if (idx > 0) HorizontalDivider()
                            Text(
                                text = path,
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { folder = path }
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                            )
                        }
                    }
                }
            }

            // Optional Name field (defaults to folder basename)
            val defaultNamePlaceholder = remember(folder) {
                var path = folder.trim()
                while (path.length > 1 && path.endsWith('/')) path = path.dropLast(1)
                if (path.isEmpty() || path == "~") "Optional name"
                else path.substringAfterLast('/').ifEmpty { "Optional name" }
            }
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Name") },
                placeholder = { Text(defaultNamePlaceholder) },
                singleLine = true,
                supportingText = { Text("Optional. Defaults to the folder's name.") },
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { startCreate() }),
                modifier = Modifier.fillMaxWidth(),
            )

            // Skip permissions toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Skip permission prompts", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "The agent then acts without asking first.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = skipPermissions, onCheckedChange = { skipPermissions = it })
            }

            Spacer(Modifier.height(8.dp))
        }
    }
}
