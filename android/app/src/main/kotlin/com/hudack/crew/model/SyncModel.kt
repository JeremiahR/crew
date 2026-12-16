package com.hudack.crew.model

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.hudack.crew.kit.Directory
import com.hudack.crew.kit.DirectoryComputer
import com.hudack.crew.kit.SyncClient
import com.hudack.crew.kit.SyncError
import com.hudack.crew.kit.SyncedConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.security.SecureRandom

/** Keeps the phone's computer list and config in sync with a Crew hub (docs/sync.md). */
class SyncModel(
    private val context: Context,
    private val app: AppModel,
) {
    val store = SyncStore(context)

    var hubUrlText by mutableStateOf(store.hubUrl)
    var isSignedIn by mutableStateOf(SyncClient.parseHubUrl(store.hubUrl) != null && store.loadToken() != null)
        private set
    var email by mutableStateOf(store.email)
        private set
    var isSyncing by mutableStateOf(false)
        private set
    var isAuthenticating by mutableStateOf(false)
        private set
    var lastSyncedAtMs by mutableStateOf<Long?>(null)
        private set
    var lastError by mutableStateOf<String?>(null)
        private set
    var remoteDirectory by mutableStateOf(store.loadDirectory())
        private set
    var remoteConfig by mutableStateOf(store.loadConfig())
        private set

    var config: ConfigModel? = null

    private var pollJob: Job? = null
    private var mutationJob: Job? = null
    private val pendingMutations = ArrayList<(List<DirectoryComputer>) -> List<DirectoryComputer>>()
    private var configMutationJob: Job? = null
    private val pendingConfigMutations = ArrayList<(JsonObject) -> JsonObject>()
    private var lastPollAttemptMs: Long? = null

    private var pendingAuthHubUrl: String? = null
    private var pendingAuthState: String? = null

    val parsedHubUrl: String? get() = SyncClient.parseHubUrl(hubUrlText)
    val parsedHubHost: String? get() = SyncClient.hostOf(hubUrlText)

    /** True when signed in to a brand-new empty hub while this phone already has local computers. */
    val canUploadExisting: Boolean
        get() {
            if (!isSignedIn) return false
            val remote = remoteDirectory ?: return false
            return remote.version == 0 && remote.computers.isEmpty() && app.computers.isNotEmpty()
        }

    private val client: SyncClient?
        get() {
            val url = SyncClient.parseHubUrl(store.hubUrl) ?: return null
            val token = store.loadToken() ?: return null
            return SyncClient(hubUrl = url, token = token)
        }

    // Auth

    fun signInWithBrowser(activityContext: Context = context) {
        if (isAuthenticating) return
        val url = SyncClient.parseHubUrl(hubUrlText)
        if (url == null) {
            lastError = "Enter a valid hub URL, such as https://hub.example.com."
            return
        }
        hubUrlText = url
        store.hubUrl = url

        val state = randomState()
        val loginUrl = SyncClient(hubUrl = url).loginUrl(redirectUri = REDIRECT_URI, state = state)
        pendingAuthHubUrl = url
        pendingAuthState = state
        isAuthenticating = true
        lastError = null

        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(loginUrl)).apply {
            if (activityContext === context) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            activityContext.startActivity(intent)
        } catch (_: Exception) {
            pendingAuthHubUrl = null
            pendingAuthState = null
            isAuthenticating = false
            lastError = "Couldn't open the browser to sign in."
        }
    }

    /** Handles the `crew://auth?code=...&state=...` deep link callback from the browser. */
    fun handleAuthCallback(uri: Uri?) {
        if (uri == null || uri.scheme?.lowercase() != CALLBACK_SCHEME) return
        val hubUrl = pendingAuthHubUrl
        val expectedState = pendingAuthState
        pendingAuthHubUrl = null
        pendingAuthState = null
        if (hubUrl == null || expectedState == null) return

        val err = uri.getQueryParameter("error")
        if (!err.isNullOrEmpty()) {
            isAuthenticating = false
            lastError = err
            return
        }
        val returnedState = uri.getQueryParameter("state")
        if (returnedState != expectedState) {
            isAuthenticating = false
            lastError = "Sign-in state didn't match. Try again."
            return
        }
        val code = uri.getQueryParameter("code")
        if (code.isNullOrEmpty()) {
            isAuthenticating = false
            lastError = "Sign-in didn't include an exchange code."
            return
        }

        val label = listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .ifBlank { "Android" }

        app.scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    SyncClient(hubUrl = hubUrl).exchangeCode(code, label)
                }
                if (!store.saveToken(result.token)) {
                    lastError = "Android Keystore didn't accept the sync token."
                    return@launch
                }
                store.hubUrl = hubUrl
                store.email = result.email
                store.saveDirectory(null)
                store.saveConfig(null)
                hubUrlText = hubUrl
                email = result.email
                remoteDirectory = null
                remoteConfig = null
                isSignedIn = true
                lastError = null
                becameActive(force = true)
            } catch (e: Exception) {
                lastError = e.message ?: e.toString()
            } finally {
                isAuthenticating = false
            }
        }
    }

    /** Connects directly with a pasted bearer token. */
    fun connectWithToken(rawToken: String) {
        val url = SyncClient.parseHubUrl(hubUrlText)
        if (url == null) {
            lastError = "Enter a valid hub URL, such as https://hub.example.com."
            return
        }
        val token = SyncStore.cleanToken(rawToken)
        if (token.isEmpty()) {
            lastError = "Paste a bearer token."
            return
        }
        if (!store.saveToken(token)) {
            lastError = "Android Keystore didn't accept the sync token."
            return
        }
        hubUrlText = url
        store.hubUrl = url
        store.email = ""
        store.saveDirectory(null)
        store.saveConfig(null)
        email = ""
        remoteDirectory = null
        remoteConfig = null
        isSignedIn = true
        lastError = null
        becameActive(force = true)
    }

    fun signOut() {
        pollJob?.cancel()
        pollJob = null
        mutationJob?.cancel()
        mutationJob = null
        pendingMutations.clear()
        configMutationJob?.cancel()
        configMutationJob = null
        pendingConfigMutations.clear()

        val existingClient = client
        store.deleteToken()
        store.email = ""
        store.saveDirectory(null)
        store.saveConfig(null)

        isSignedIn = false
        email = ""
        remoteDirectory = null
        remoteConfig = null
        lastSyncedAtMs = null
        lastError = null

        if (existingClient != null) {
            app.scope.launch(Dispatchers.IO) { existingClient.logout() }
        }
    }

    // Polling & Reconciliation

    fun becameActive(force: Boolean = false) {
        if (!isSignedIn) return
        val now = System.currentTimeMillis()
        val last = lastPollAttemptMs
        if (!force && pollJob?.isActive == true && last != null && now - last < 2_000L) {
            return
        }
        pollJob?.cancel()
        pollJob = app.scope.launch {
            syncNow()
            while (isActive && isSignedIn) {
                delay(POLL_INTERVAL_MS)
                if (!isActive || !isSignedIn) break
                syncNow()
            }
        }
    }

    fun wentToBackground() {
        pollJob?.cancel()
        pollJob = null
        // If user cancelled browser sign-in by switching back without callback, reset spinner.
        if (isAuthenticating && pendingAuthHubUrl == null) {
            isAuthenticating = false
        }
    }

    suspend fun syncNow() {
        val c = client ?: return
        if (!isSignedIn || isSyncing || mutationJob?.isActive == true) return

        lastPollAttemptMs = System.currentTimeMillis()
        isSyncing = true
        try {
            val directory = withContext(Dispatchers.IO) { c.fetchDirectory() }
            applyRemoteDirectory(directory)
            // Config sync is best-effort so older hubs without /v1/config stay usable.
            if (configMutationJob?.isActive != true) {
                val fetchedConfig = runCatching { withContext(Dispatchers.IO) { c.fetchConfig() } }.getOrNull()
                if (fetchedConfig != null) applyRemoteConfig(fetchedConfig)
            }
            lastSyncedAtMs = System.currentTimeMillis()
            lastError = null
        } catch (_: SyncError.Unauthorized) {
            lastError = SyncError.Unauthorized.message
            pollJob?.cancel()
            pollJob = null
        } catch (e: Exception) {
            lastError = e.message ?: e.toString()
        } finally {
            isSyncing = false
        }
    }

    private fun applyRemoteDirectory(directory: Directory) {
        remoteDirectory = directory
        store.saveDirectory(directory)
        // Don't wipe pre-existing local computers when signing into an empty hub.
        if (directory.version == 0 && directory.computers.isEmpty() && app.computers.isNotEmpty()) {
            return
        }
        app.reconcile(directory.computers)
    }

    private fun applyRemoteConfig(synced: SyncedConfig) {
        remoteConfig = synced
        store.saveConfig(synced)
        config?.applySynced(synced)
    }

    // Config mutations

    fun enqueueConfigMutation(transform: (JsonObject) -> JsonObject) {
        if (!isSignedIn) return
        pendingConfigMutations.add(transform)
        if (configMutationJob?.isActive != true) {
            configMutationJob = app.scope.launch { drainConfigMutations() }
        }
    }

    private suspend fun drainConfigMutations() {
        try {
            while (pendingConfigMutations.isNotEmpty()) {
                val c = client
                if (!isSignedIn || c == null) {
                    pendingConfigMutations.clear()
                    return
                }
                val batch = pendingConfigMutations.toList()
                pendingConfigMutations.clear()
                try {
                    val initial = remoteConfig ?: withContext(Dispatchers.IO) { c.fetchConfig() }
                    val updated = withContext(Dispatchers.IO) {
                        c.mutateConfig(initial) { current ->
                            batch.fold(current) { cfg, fn -> fn(cfg) }
                        }
                    }
                    remoteConfig = updated
                    store.saveConfig(updated)
                    if (pendingConfigMutations.isEmpty()) {
                        config?.applySynced(updated)
                    }
                } catch (conflict: SyncError.ConfigConflict) {
                    applyRemoteConfig(conflict.latest)
                } catch (_: Exception) {
                    // Keep local flat file intact; next sync will reconcile.
                }
            }
        } finally {
            configMutationJob = null
        }
    }

    // Directory mutations

    fun uploadExistingComputers() {
        val c = client ?: return
        if (!isSignedIn || app.computers.isEmpty()) return
        val localEntries = app.computers.map { DirectoryComputer(id = it.id, name = it.name, address = it.address) }
        val initial = remoteDirectory ?: Directory()

        app.scope.launch {
            isSyncing = true
            try {
                val updated = withContext(Dispatchers.IO) {
                    c.mutateDirectory(initial) { current ->
                        val merged = current.toMutableList()
                        val seenIds = current.mapTo(HashSet()) { it.id }
                        val seenAddresses = current.mapTo(HashSet()) { it.address }
                        for (entry in localEntries) {
                            if (entry.id !in seenIds && entry.address !in seenAddresses) {
                                merged.add(entry)
                                seenIds.add(entry.id)
                                seenAddresses.add(entry.address)
                            }
                        }
                        merged
                    }
                }
                applyRemoteDirectory(updated)
                lastSyncedAtMs = System.currentTimeMillis()
                lastError = null
            } catch (_: SyncError.Unauthorized) {
                lastError = SyncError.Unauthorized.message
                pollJob?.cancel()
                pollJob = null
            } catch (e: Exception) {
                lastError = e.message ?: e.toString()
            } finally {
                isSyncing = false
            }
        }
    }

    fun enqueueMutation(transform: (List<DirectoryComputer>) -> List<DirectoryComputer>) {
        if (!isSignedIn || canUploadExisting) return
        pendingMutations.add(transform)
        if (mutationJob?.isActive != true) {
            mutationJob = app.scope.launch { drainMutations() }
        }
    }

    private suspend fun drainMutations() {
        try {
            while (pendingMutations.isNotEmpty()) {
                val c = client
                if (!isSignedIn || c == null) {
                    pendingMutations.clear()
                    return
                }
                val batch = pendingMutations.toList()
                pendingMutations.clear()

                isSyncing = true
                try {
                    val initial = remoteDirectory ?: withContext(Dispatchers.IO) { c.fetchDirectory() }
                    val updated = withContext(Dispatchers.IO) {
                        c.mutateDirectory(initial) { current ->
                            batch.fold(current) { list, fn -> fn(list) }
                        }
                    }
                    remoteDirectory = updated
                    store.saveDirectory(updated)
                    lastSyncedAtMs = System.currentTimeMillis()
                    lastError = null
                    if (pendingMutations.isEmpty()) {
                        app.reconcile(updated.computers)
                    }
                } catch (_: SyncError.Unauthorized) {
                    lastError = SyncError.Unauthorized.message
                    pollJob?.cancel()
                    pollJob = null
                    pendingMutations.clear()
                } catch (conflict: SyncError.Conflict) {
                    applyRemoteDirectory(conflict.latest)
                    lastError = conflict.message
                } catch (e: Exception) {
                    lastError = e.message ?: e.toString()
                } finally {
                    isSyncing = false
                }
            }
        } finally {
            mutationJob = null
        }
    }

    companion object {
        const val CALLBACK_SCHEME = "crew"
        const val REDIRECT_URI = "crew://auth"
        const val POLL_INTERVAL_MS = 180_000L

        private fun randomState(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
