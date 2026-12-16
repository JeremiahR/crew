package com.hudack.crew

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.hudack.crew.ui.AgentScreen
import com.hudack.crew.ui.AgentsScreen
import com.hudack.crew.ui.ComputersScreen
import com.hudack.crew.ui.NewAgentSheet
import com.hudack.crew.ui.TranscriptSheet
import com.hudack.crew.ui.VoiceBar
import com.hudack.crew.ui.VoiceButton
import com.hudack.crew.ui.VoiceSettingsScreen

class MainActivity : ComponentActivity() {
    private val crewApp get() = application as CrewApp
    private val appModel get() = crewApp.appModel
    private val configModel get() = crewApp.configModel
    private val syncModel get() = crewApp.syncModel
    private val voiceModel get() = crewApp.voiceModel

    private var isForeground by mutableStateOf(false)
    private var pendingMicCallback: ((Boolean) -> Unit)? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true
        pendingMicCallback?.invoke(micGranted)
        pendingMicCallback = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        voiceModel.requestMicPermission = { onResult ->
            pendingMicCallback = onResult
            val perms = buildList {
                add(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }.toTypedArray()
            permissionLauncher.launch(perms)
        }

        handleDeepLink(intent)

        setContent {
            CrewTheme {
                CrewRoot()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLink(intent)
    }

    private fun handleDeepLink(intent: Intent?) {
        val data = intent?.data ?: return
        syncModel.handleAuthCallback(data)
    }

    override fun onDestroy() {
        voiceModel.requestMicPermission = null
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        isForeground = true
        appModel.connectAll()
        syncModel.becameActive()
    }

    override fun onStop() {
        super.onStop()
        isForeground = false
        syncModel.wentToBackground()
        // Keep SSH connections alive in the background while voice is active
        // (backed by VoiceService), so it can hear and answer agents with the phone locked.
        if (!voiceModel.voiceOn) {
            appModel.disconnectAll()
        }
    }

    @Composable
    private fun CrewRoot() {
        val model = appModel
        val config = configModel
        val sync = syncModel
        val voice = voiceModel
        var showingComputers by remember { mutableStateOf(false) }
        var showingNewAgent by remember { mutableStateOf(false) }

        LaunchedEffect(voice.voiceOn, isForeground) {
            if (!voice.voiceOn && !isForeground) {
                model.disconnectAll()
            }
        }

        val openRef = model.currentAgent

        Box(modifier = Modifier.fillMaxSize()) {
            when {
                voice.showingSettings -> {
                    BackHandler { voice.showingSettings = false }
                    VoiceSettingsScreen(
                        app = model,
                        config = config,
                        voice = voice,
                        onDone = { voice.showingSettings = false },
                    )
                }
                showingComputers -> {
                    BackHandler { showingComputers = false }
                    ComputersScreen(
                        model = model,
                        sync = sync,
                        onDone = { showingComputers = false },
                    )
                }
                openRef != null -> {
                    BackHandler { model.currentAgent = null }
                    AgentScreen(
                        ref = openRef,
                        model = model,
                        config = config,
                        onBack = { model.currentAgent = null },
                        voiceAction = { VoiceButton(voice) },
                    )
                }
                else -> {
                    AgentsScreen(
                        model = model,
                        sync = sync,
                        onOpenAgent = { model.currentAgent = it },
                        onOpenComputers = { showingComputers = true },
                        onOpenNewAgent = { showingNewAgent = true },
                        voiceAction = { VoiceButton(voice) },
                    )
                }
            }

            if (!voice.showingSettings && !voice.showingTranscript) {
                VoiceBar(
                    voice = voice,
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        }

        if (showingNewAgent) {
            NewAgentSheet(
                model = model,
                onDismiss = { showingNewAgent = false },
                onCreated = { model.currentAgent = it },
            )
        }

        if (voice.showingTranscript) {
            TranscriptSheet(
                voice = voice,
                onDismiss = { voice.showingTranscript = false },
            )
        }
    }
}
