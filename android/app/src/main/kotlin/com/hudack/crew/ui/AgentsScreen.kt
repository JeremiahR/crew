package com.hudack.crew.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.GppMaybe
import androidx.compose.material.icons.filled.MoreVert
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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hudack.crew.CrewOrange
import com.hudack.crew.StatusDot
import com.hudack.crew.kit.Connection
import com.hudack.crew.model.AgentRef
import com.hudack.crew.model.AppModel
import com.hudack.crew.model.SyncModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Home: every agent on every computer, with the ones waiting for you first. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentsScreen(
    model: AppModel,
    sync: SyncModel,
    onOpenAgent: (AgentRef) -> Unit,
    onOpenComputers: () -> Unit,
    onOpenNewAgent: () -> Unit,
    voiceAction: @Composable () -> Unit = {},
) {
    var renaming by remember { mutableStateOf<AppModel.Entry?>(null) }
    var closing by remember { mutableStateOf<AppModel.Entry?>(null) }
    var newName by remember { mutableStateOf("") }
    var refreshing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Crew", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onOpenComputers) {
                        Icon(Icons.Default.Dns, contentDescription = "Computers")
                    }
                },
                actions = {
                    voiceAction()
                    IconButton(
                        onClick = onOpenNewAgent,
                        enabled = model.connectedHosts.isNotEmpty(),
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "New agent")
                    }
                },
            )
        },
    ) { innerPadding ->
        if (model.computers.isEmpty()) {
            WelcomeEmptyView(
                onAddComputer = onOpenComputers,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            )
        } else {
            val waiting = model.waiting
            PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = {
                    refreshing = true
                    model.connectAll()
                    scope.launch {
                        sync.syncNow()
                        delay(300)
                        refreshing = false
                    }
                },
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (waiting.isNotEmpty()) {
                        item(key = "header-waiting") {
                            SectionHeader("Waiting for you")
                        }
                        items(waiting, key = { "waiting-${it.ref.computerId}-${it.ref.agentId}" }) { entry ->
                            AgentRowCard(
                                entry = entry,
                                showComputer = true,
                                onClick = { onOpenAgent(entry.ref) },
                                onRename = {
                                    newName = entry.agent.name
                                    renaming = entry
                                },
                                onRestart = { entry.host.restart(entry.agent.id) },
                                onClose = { closing = entry },
                            )
                        }
                        item(key = "spacer-waiting") { Spacer(Modifier.height(4.dp)) }
                    }

                    for (host in model.orderedHosts) {
                        item(key = "header-${host.computer.id}") {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
                            ) {
                                SectionHeader(host.name)
                                if (host.state == Connection.State.Connecting) {
                                    Spacer(Modifier.width(8.dp))
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(14.dp),
                                        strokeWidth = 2.dp,
                                    )
                                }
                            }
                        }

                        val problem = host.problem
                        if (problem != null) {
                            item(key = "problem-${host.computer.id}") {
                                Card(
                                    colors = CardDefaults.cardColors(
                                        containerColor = MaterialTheme.colorScheme.surface,
                                    ),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(Modifier.padding(16.dp)) {
                                        Text(
                                            text = problem,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Spacer(Modifier.height(10.dp))
                                        OutlinedButton(onClick = { host.connect() }) {
                                            Text("Try again")
                                        }
                                    }
                                }
                            }
                        } else if (host.state == Connection.State.Connected && host.agents.isEmpty()) {
                            item(key = "empty-${host.computer.id}") {
                                Text(
                                    text = "No agents on ${host.name}.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
                                )
                            }
                        }

                        items(
                            items = host.agents,
                            key = { "agent-${host.computer.id}-${it.id}" },
                        ) { agent ->
                            val entry = AppModel.Entry(host, agent)
                            AgentRowCard(
                                entry = entry,
                                showComputer = false,
                                onClick = { onOpenAgent(entry.ref) },
                                onRename = {
                                    newName = agent.name
                                    renaming = entry
                                },
                                onRestart = { host.restart(agent.id) },
                                onClose = { closing = entry },
                            )
                        }
                    }

                    item(key = "bottom-pad") { Spacer(Modifier.height(72.dp)) }
                }
            }
        }
    }

    renaming?.let { entry ->
        AlertDialog(
            onDismissRequest = { renaming = null },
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
                        entry.host.rename(entry.agent.id, newName.trim())
                        renaming = null
                    },
                    enabled = newName.isNotBlank(),
                ) { Text("Rename") }
            },
            dismissButton = {
                TextButton(onClick = { renaming = null }) { Text("Cancel") }
            },
        )
    }

    closing?.let { entry ->
        AlertDialog(
            onDismissRequest = { closing = null },
            title = { Text("Close ${entry.agent.name}?") },
            text = { Text("This stops the agent and forgets it.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        entry.host.close(entry.agent.id)
                        closing = null
                    },
                ) {
                    Text("Close", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { closing = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 4.dp),
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AgentRowCard(
    entry: AppModel.Entry,
    showComputer: Boolean,
    onClick: () -> Unit,
    onRename: () -> Unit,
    onRestart: () -> Unit,
    onClose: () -> Unit,
) {
    val agent = entry.agent
    var menuOpen by remember { mutableStateOf(false) }

    val subtitle = when {
        agent.error.isNotEmpty() -> agent.error
        agent.needsYou && agent.message.isNotEmpty() ->
            if (showComputer) "${entry.host.name} \u00b7 ${agent.message}" else agent.message
        else -> {
            val detail = agent.title.ifEmpty { entry.host.displayPath(agent.directory) }
            if (showComputer) "${entry.host.name} \u00b7 $detail" else detail
        }
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = onClick,
                onLongClick = { menuOpen = true },
            ),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
        ) {
            StatusDot(status = agent.status)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = agent.name,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (agent.skipPermissions) {
                        Spacer(Modifier.width(6.dp))
                        Icon(
                            imageVector = Icons.Default.GppMaybe,
                            contentDescription = "Runs without permission prompts",
                            tint = CrewOrange,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (showComputer && agent.needsYou) 3 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = agent.agentName,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
            )
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = "Agent actions",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text("Rename") },
                        onClick = { menuOpen = false; onRename() },
                    )
                    DropdownMenuItem(
                        text = { Text("Restart") },
                        onClick = { menuOpen = false; onRestart() },
                    )
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text("Close", color = MaterialTheme.colorScheme.error) },
                        onClick = { menuOpen = false; onClose() },
                    )
                }
            }
        }
    }
}

@Composable
private fun WelcomeEmptyView(onAddComputer: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = modifier.padding(32.dp),
    ) {
        Icon(
            imageVector = Icons.Default.Dns,
            contentDescription = null,
            modifier = Modifier.size(56.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = "No computers yet",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Add a computer that runs Crew's agents, and watch and answer them from here.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(20.dp))
        Button(onClick = onAddComputer) {
            Text("Add a computer")
        }
    }
}
