package com.hudack.crew.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.hudack.crew.CrewOrange
import com.hudack.crew.kit.Connection
import com.hudack.crew.kit.ssh.SSHEndpoint
import com.hudack.crew.model.AppModel
import com.hudack.crew.model.HostModel
import com.hudack.crew.model.SyncModel
import com.hudack.crew.model.SyncStore
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/** Computers list, ordering, hub sync, and this phone's SSH key. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ComputersScreen(
    model: AppModel,
    sync: SyncModel,
    onDone: () -> Unit,
) {
    var adding by remember { mutableStateOf(false) }
    var detailId by remember { mutableStateOf<String?>(null) }

    if (detailId != null) {
        ComputerDetailScreen(
            model = model,
            computerId = detailId!!,
            onBack = { detailId = null },
        )
        return
    }

    if (adding) {
        AddComputerScreen(
            model = model,
            onDismiss = { adding = false },
        )
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Computers") },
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
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            itemsIndexed(model.computers, key = { _, c -> c.id }) { index, computer ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { detailId = computer.id },
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(computer.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                            Text(
                                computer.address,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (model.computers.size > 1) {
                            IconButton(
                                onClick = { model.move(index, index - 1) },
                                enabled = index > 0,
                            ) {
                                Icon(Icons.Default.ArrowUpward, contentDescription = "Move up")
                            }
                            IconButton(
                                onClick = { model.move(index, index + 1) },
                                enabled = index < model.computers.lastIndex,
                            ) {
                                Icon(Icons.Default.ArrowDownward, contentDescription = "Move down")
                            }
                        }
                    }
                }
            }

            item(key = "add-btn") {
                Button(
                    onClick = { adding = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Add a computer")
                }
            }

            item(key = "sync-section") {
                Spacer(Modifier.height(4.dp))
                SyncSection(sync = sync)
            }

            item(key = "phone-key") {
                Spacer(Modifier.height(4.dp))
                PhoneKeySection(model = model)
            }

            item(key = "bottom-pad") { Spacer(Modifier.height(24.dp)) }
        }
    }
}

/** Syncs the computer directory and settings with a Crew hub. */
@Composable
fun SyncSection(sync: SyncModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showingToken by remember { mutableStateOf(false) }
    var token by remember { mutableStateOf("") }

    fun connectWithToken() {
        val cleaned = SyncStore.cleanToken(token)
        if (sync.parsedHubUrl == null || cleaned.isEmpty()) return
        sync.connectWithToken(cleaned)
        token = ""
        showingToken = false
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "Sync",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (sync.isSignedIn) {
                    InfoRow("Hub", sync.parsedHubHost ?: sync.hubUrlText, monospace = true)
                    HorizontalDivider()
                    InfoRow("Account", sync.email.ifEmpty { "Bearer token" })
                    if (sync.isSyncing) {
                        HorizontalDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Status", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                    } else {
                        sync.lastSyncedAtMs?.let { ts ->
                            HorizontalDivider()
                            val formatted = remember(ts) {
                                DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(ts))
                            }
                            InfoRow("Last synced", formatted)
                        }
                    }

                    if (sync.canUploadExisting) {
                        Button(
                            onClick = { sync.uploadExistingComputers() },
                            enabled = !sync.isSyncing,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Default.CloudUpload, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Upload existing computers")
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { scope.launch { sync.syncNow() } },
                            enabled = !sync.isSyncing,
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Default.Sync, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Sync now")
                        }
                        OutlinedButton(onClick = { sync.signOut() }) {
                            Text("Sign out", color = MaterialTheme.colorScheme.error)
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = sync.hubUrlText,
                        onValueChange = { sync.hubUrlText = it },
                        label = { Text("Hub URL") },
                        placeholder = { Text("https://hub.example.com", fontFamily = FontFamily.Monospace) },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Uri,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = { sync.signInWithBrowser(context) },
                        enabled = sync.parsedHubUrl != null && !sync.isAuthenticating,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Default.OpenInBrowser, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Sign in with browser")
                        if (sync.isAuthenticating) {
                            Spacer(Modifier.width(8.dp))
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showingToken = !showingToken }
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Use a bearer token", style = MaterialTheme.typography.bodyMedium)
                        Icon(
                            imageVector = if (showingToken) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = null,
                        )
                    }

                    if (showingToken) {
                        OutlinedTextField(
                            value = token,
                            onValueChange = { token = it },
                            label = { Text("Paste bearer token") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                                imeAction = ImeAction.Done,
                            ),
                            keyboardActions = KeyboardActions(onDone = { connectWithToken() }),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    val pasted = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                                    if (!pasted.isNullOrEmpty()) token = SyncStore.cleanToken(pasted)
                                },
                            ) {
                                Icon(Icons.Default.ContentPaste, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Paste")
                            }
                            Button(
                                onClick = ::connectWithToken,
                                enabled = sync.parsedHubUrl != null && SyncStore.cleanToken(token).isNotEmpty(),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Connect with token")
                            }
                        }
                    }
                }
            }
        }

        sync.lastError?.let { error ->
            Text(
                text = error,
                color = CrewOrange,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        Text(
            text = when {
                sync.canUploadExisting ->
                    "The hub directory is empty. Upload this phone's computers to share them with your other devices."
                sync.isSignedIn ->
                    "Only computer names and SSH addresses are synced. Host keys stay pinned on this phone."
                else ->
                    "Syncs your list of computers across your Mac, Linux windows, iPhone, and Android. Terminal traffic and host keys never go through the hub."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
fun PhoneKeySection(model: AppModel) {
    val context = LocalContext.current
    val key = model.key

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "This phone's key",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (key != null) {
                    SelectionContainer {
                        Text(
                            text = key.authorizedKey,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("Crew SSH key", key.installCommand))
                                Toast.makeText(context, "Copied command", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Copy command")
                        }
                        OutlinedButton(
                            onClick = {
                                val intent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, key.installCommand)
                                }
                                context.startActivity(Intent.createChooser(intent, "Share SSH key command"))
                            },
                        ) {
                            Icon(Icons.Default.Share, contentDescription = "Share command")
                        }
                    }
                } else {
                    Text(
                        text = model.keyError ?: "There's no key.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
        if (key != null) {
            Text(
                text = "Run the command on each computer, as the user Crew's agents run as. " +
                    if (key.hardwareBacked) {
                        "The key was made in this phone's hardware keystore, and never leaves it."
                    } else {
                        "The key is kept in this phone's Android Keystore."
                    },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddComputerScreen(
    model: AppModel,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    val validAddress = SSHEndpoint.parse(address) != null

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Add a computer") },
                navigationIcon = {
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                },
                actions = {
                    TextButton(
                        onClick = {
                            model.add(name = name, address = address)
                            onDismiss()
                        },
                        enabled = validAddress && model.key != null,
                    ) { Text("Add") }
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
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Name, such as Hetzner") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = address,
                onValueChange = { address = it },
                label = { Text("user@host or user@host:port") },
                singleLine = true,
                isError = address.isNotEmpty() && !validAddress,
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Uri,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            if (address.isNotEmpty() && !validAddress) {
                Text(
                    text = "Write it as user@host, or user@host:port.",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                Text(
                    text = "A computer Crew already runs agents on: add it in Crew on your computer first, " +
                        "which installs crewd there. The phone must be able to reach it over ssh.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            Spacer(Modifier.height(8.dp))
            PhoneKeySection(model = model)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ComputerDetailScreen(
    model: AppModel,
    computerId: String,
    onBack: () -> Unit,
) {
    val computer = model.computers.firstOrNull { it.id == computerId }
    val host = model.host(computerId)
    if (computer == null || host == null) {
        onBack()
        return
    }
    var name by remember(computer.id) { mutableStateOf(computer.name) }
    var confirmingRemove by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(computer.name) },
                navigationIcon = {
                    IconButton(onClick = {
                        if (name.trim() != computer.name && name.isNotBlank()) model.rename(computer.id, name)
                        onBack()
                    }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { confirmingRemove = true }) {
                        Icon(Icons.Default.Delete, contentDescription = "Remove computer", tint = MaterialTheme.colorScheme.error)
                    }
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
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            OutlinedTextField(
                value = name,
                onValueChange = {
                    name = it
                    if (it.isNotBlank()) model.rename(computer.id, it)
                },
                label = { Text("Name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    InfoRow("Address", computer.address, monospace = true)
                    HorizontalDivider()
                    InfoRow("Status", statusLabel(host))
                    host.connection.welcome?.let { welcome ->
                        HorizontalDivider()
                        InfoRow("crewd", welcome.crewdVersion.ifEmpty { "before 0.3.0" })
                        HorizontalDivider()
                        InfoRow("Hostname", welcome.host)
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Host key",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    SelectionContainer {
                        Text(
                            text = computer.hostKeyFingerprint ?: "Not connected yet",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
                Text(
                    text = "Kept from the first connection. If the computer's key changes, Crew won't connect: remove the computer and add it again.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Button(
                onClick = { host.connect() },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Connect again")
            }
        }
    }

    if (confirmingRemove) {
        AlertDialog(
            onDismissRequest = { confirmingRemove = false },
            title = { Text("Remove ${computer.name}?") },
            text = { Text("Agents running there won't be affected.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmingRemove = false
                    model.remove(computer.id)
                    onBack()
                }) {
                    Text("Remove", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmingRemove = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun InfoRow(label: String, value: String, monospace: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(12.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
        )
    }
}

private fun statusLabel(host: HostModel): String = when (host.state) {
    Connection.State.Connected -> "Connected"
    Connection.State.Connecting -> "Connecting\u2026"
    Connection.State.Disconnected -> "Not connected"
    else -> host.problem ?: "Not connected"
}
