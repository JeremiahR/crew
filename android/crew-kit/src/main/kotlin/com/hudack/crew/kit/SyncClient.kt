package com.hudack.crew.kit

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * A computer entry in the hub's synced directory (docs/sync.md).
 * Unknown JSON fields are preserved in [extra] across read-modify-write cycles so
 * older and newer clients stay forward-compatible.
 */
@Serializable(with = DirectoryComputerSerializer::class)
data class DirectoryComputer(
    val id: String,
    val name: String,
    val address: String,
    val extra: Map<String, JsonElement> = emptyMap(),
)

object DirectoryComputerSerializer : KSerializer<DirectoryComputer> {
    private val knownKeys = setOf("id", "name", "address")
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("DirectoryComputer")

    override fun deserialize(decoder: Decoder): DirectoryComputer {
        val jsonDecoder = decoder as? JsonDecoder
            ?: error("DirectoryComputer can only be deserialized from JSON")
        val obj = jsonDecoder.decodeJsonElement().jsonObject
        val id = obj["id"]?.jsonPrimitive?.takeIf { it.isString }?.content
            ?: error("Missing 'id' in DirectoryComputer")
        val name = obj["name"]?.jsonPrimitive?.takeIf { it.isString }?.content
            ?: error("Missing 'name' in DirectoryComputer")
        val address = obj["address"]?.jsonPrimitive?.takeIf { it.isString }?.content
            ?: error("Missing 'address' in DirectoryComputer")
        val extra = obj.filterKeys { it !in knownKeys }
        return DirectoryComputer(id = id, name = name, address = address, extra = extra)
    }

    override fun serialize(encoder: Encoder, value: DirectoryComputer) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: error("DirectoryComputer can only be serialized to JSON")
        val map = LinkedHashMap<String, JsonElement>()
        for ((k, v) in value.extra) {
            if (k !in knownKeys) map[k] = v
        }
        map["id"] = JsonPrimitive(value.id)
        map["name"] = JsonPrimitive(value.name)
        map["address"] = JsonPrimitive(value.address)
        jsonEncoder.encodeJsonElement(JsonObject(map))
    }
}

/** The versioned computer directory stored by the sync hub. */
@Serializable
data class Directory(
    val version: Int = 0,
    val computers: List<DirectoryComputer> = emptyList(),
)

/** The versioned desktop + mobile configuration bundle stored by the sync hub. */
@Serializable
data class SyncedConfig(
    val version: Int = 0,
    val config: JsonObject = buildJsonObject {
        put("desktop", JsonObject(emptyMap()))
        put("ios", JsonObject(emptyMap()))
    },
) {
    val desktop: JsonObject get() = config["desktop"] as? JsonObject ?: JsonObject(emptyMap())
    val ios: JsonObject get() = config["ios"] as? JsonObject ?: JsonObject(emptyMap())
}

/** The bearer token and account email returned by `POST /v1/auth/exchange`. */
@Serializable
data class AuthExchangeResult(
    val token: String,
    val email: String = "",
)

sealed class SyncError(override val message: String) : Exception(message) {
    data object MissingToken : SyncError("Not signed in to a sync hub.")
    data object Unauthorized : SyncError("Sync session expired or was revoked. Sign in again.")
    data class Conflict(val latest: Directory) : SyncError("The computer list changed on another device.")
    data class ConfigConflict(val latest: SyncedConfig) : SyncError("Configuration changed on another device.")
    data class HttpError(val status: Int, val detail: String) : SyncError(
        if (detail.isEmpty()) "The sync hub returned HTTP $status." else "The sync hub returned HTTP $status: $detail"
    )
    data class InvalidResponse(val detail: String) : SyncError(detail)
}

/** HTTP request/response abstraction for [SyncClient] (injectable for JVM tests). */
data class SyncHttpRequest(
    val url: String,
    val method: String,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null,
)

data class SyncHttpResponse(
    val statusCode: Int,
    val body: ByteArray,
)

fun interface SyncHttpTransport {
    fun execute(request: SyncHttpRequest): SyncHttpResponse
}

/**
 * HTTP client for the Crew sync hub (docs/sync.md).
 * Blocking methods should be called off the main thread (e.g. `Dispatchers.IO`).
 */
class SyncClient(
    hubUrl: String,
    token: String? = null,
    private val transport: SyncHttpTransport = defaultTransport,
) {
    val hubUrl: String = normalizeBaseUrl(hubUrl)
    val token: String? = token?.takeIf { it.isNotEmpty() }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    // Auth

    /** Browser sign-in URL for Cloudflare Access (`GET /auth/login`). */
    fun loginUrl(redirectUri: String, state: String): String {
        val encRedirect = URLEncoder.encode(redirectUri, StandardCharsets.UTF_8.name())
        val encState = URLEncoder.encode(state, StandardCharsets.UTF_8.name())
        return "$hubUrl/auth/login?redirect_uri=$encRedirect&state=$encState"
    }

    /** Exchanges a short-lived one-time code from `/auth/login` for a bearer token. */
    fun exchangeCode(code: String, label: String): AuthExchangeResult {
        val body = buildJsonObject {
            put("code", code)
            put("label", label)
        }.toString().toByteArray(StandardCharsets.UTF_8)
        val req = makeRequest(
            path = "/v1/auth/exchange",
            method = "POST",
            authenticated = false,
            contentType = "application/json",
            body = body,
        )
        val res = transport.execute(req)
        return when (res.statusCode) {
            200 -> decode(res.body) { json.decodeFromString(AuthExchangeResult.serializer(), it) }
            401 -> throw SyncError.Unauthorized
            else -> throw SyncError.HttpError(res.statusCode, errorMessage(res.body))
        }
    }

    /** Best-effort revocation of the current bearer token. */
    fun logout() {
        if (token == null) return
        runCatching {
            transport.execute(makeRequest(path = "/v1/auth/logout", method = "POST", authenticated = true))
        }
    }

    // Directory

    /** Reads the current versioned directory (`GET /v1/directory`). */
    fun fetchDirectory(): Directory {
        if (token == null) throw SyncError.MissingToken
        val res = transport.execute(makeRequest(path = "/v1/directory", method = "GET", authenticated = true))
        return when (res.statusCode) {
            200 -> decode(res.body) { json.decodeFromString(Directory.serializer(), it) }
            401 -> throw SyncError.Unauthorized
            else -> throw SyncError.HttpError(res.statusCode, errorMessage(res.body))
        }
    }

    /** Writes the directory with optimistic concurrency (`PUT /v1/directory`). */
    fun putDirectory(directory: Directory): Directory {
        if (token == null) throw SyncError.MissingToken
        val body = json.encodeToString(Directory.serializer(), directory).toByteArray(StandardCharsets.UTF_8)
        val res = transport.execute(
            makeRequest(
                path = "/v1/directory",
                method = "PUT",
                authenticated = true,
                contentType = "application/json",
                body = body,
            )
        )
        return when (res.statusCode) {
            200 -> decode(res.body) { json.decodeFromString(Directory.serializer(), it) }
            409 -> {
                val latest = decode(res.body) { json.decodeFromString(Directory.serializer(), it) }
                throw SyncError.Conflict(latest)
            }
            401 -> throw SyncError.Unauthorized
            else -> throw SyncError.HttpError(res.statusCode, errorMessage(res.body))
        }
    }

    /** Applies [apply] to the computer list and writes it back, retrying on `409 Conflict`. */
    fun mutateDirectory(
        initial: Directory,
        maxRetries: Int = 3,
        apply: (List<DirectoryComputer>) -> List<DirectoryComputer>,
    ): Directory {
        var current = initial
        val attempts = maxOf(0, maxRetries)
        for (attempt in 0..attempts) {
            val candidate = Directory(version = current.version, computers = apply(current.computers))
            try {
                return putDirectory(candidate)
            } catch (conflict: SyncError.Conflict) {
                current = conflict.latest
                if (attempt == attempts) throw conflict
            }
        }
        throw SyncError.Conflict(current)
    }

    // Config

    /** Reads the current versioned config bundle (`GET /v1/config`). */
    fun fetchConfig(): SyncedConfig {
        if (token == null) throw SyncError.MissingToken
        val res = transport.execute(makeRequest(path = "/v1/config", method = "GET", authenticated = true))
        return when (res.statusCode) {
            200 -> decode(res.body) { json.decodeFromString(SyncedConfig.serializer(), it) }
            401 -> throw SyncError.Unauthorized
            else -> throw SyncError.HttpError(res.statusCode, errorMessage(res.body))
        }
    }

    /** Writes the config bundle with optimistic concurrency (`PUT /v1/config`). */
    fun putConfig(synced: SyncedConfig): SyncedConfig {
        if (token == null) throw SyncError.MissingToken
        val body = json.encodeToString(SyncedConfig.serializer(), synced).toByteArray(StandardCharsets.UTF_8)
        val res = transport.execute(
            makeRequest(
                path = "/v1/config",
                method = "PUT",
                authenticated = true,
                contentType = "application/json",
                body = body,
            )
        )
        return when (res.statusCode) {
            200 -> decode(res.body) { json.decodeFromString(SyncedConfig.serializer(), it) }
            409 -> {
                val latest = decode(res.body) { json.decodeFromString(SyncedConfig.serializer(), it) }
                throw SyncError.ConfigConflict(latest)
            }
            401 -> throw SyncError.Unauthorized
            else -> throw SyncError.HttpError(res.statusCode, errorMessage(res.body))
        }
    }

    /** Applies [apply] to the config bundle and writes it back, retrying on `409 Conflict`. */
    fun mutateConfig(
        initial: SyncedConfig,
        maxRetries: Int = 3,
        apply: (JsonObject) -> JsonObject,
    ): SyncedConfig {
        var current = initial
        val attempts = maxOf(0, maxRetries)
        for (attempt in 0..attempts) {
            val candidate = SyncedConfig(version = current.version, config = apply(current.config))
            try {
                return putConfig(candidate)
            } catch (conflict: SyncError.ConfigConflict) {
                current = conflict.latest
                if (attempt == attempts) throw conflict
            }
        }
        throw SyncError.ConfigConflict(current)
    }

    // Helpers

    private fun makeRequest(
        path: String,
        method: String,
        authenticated: Boolean,
        contentType: String? = null,
        body: ByteArray? = null,
    ): SyncHttpRequest {
        val headers = LinkedHashMap<String, String>()
        headers["Accept"] = "application/json"
        if (contentType != null) headers["Content-Type"] = contentType
        if (authenticated && token != null) headers["Authorization"] = "Bearer $token"
        return SyncHttpRequest(url = hubUrl + path, method = method, headers = headers, body = body)
    }

    private fun <T> decode(data: ByteArray, parse: (String) -> T): T {
        return try {
            parse(String(data, StandardCharsets.UTF_8))
        } catch (e: Exception) {
            throw SyncError.InvalidResponse("Couldn't read the sync hub's response: ${e.message ?: e}")
        }
    }

    private fun errorMessage(data: ByteArray): String {
        val text = String(data, StandardCharsets.UTF_8).trim()
        val parsed = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
        val msg = parsed?.get("error")?.jsonPrimitive?.contentOrNull
        if (!msg.isNullOrEmpty()) return msg
        return if (text.length > 200) text.substring(0, 199) + "\u2026" else text
    }

    companion object {
        fun normalizeBaseUrl(raw: String): String {
            var s = raw.trim()
            while (s.endsWith('/')) s = s.dropLast(1)
            return s
        }

        /**
         * Parses user-entered hub URL text, defaulting to `https://` when no scheme is
         * typed and stripping trailing slashes. Returns null when invalid.
         */
        fun parseHubUrl(raw: String): String? {
            var trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            if (!trimmed.contains("://")) {
                trimmed = "https://$trimmed"
            }
            while (trimmed.endsWith('/')) trimmed = trimmed.dropLast(1)
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "https" && scheme != "http") return null
            val host = uri.host ?: return null
            if (host.isEmpty()) return null
            return trimmed
        }

        fun hostOf(raw: String): String? =
            parseHubUrl(raw)?.let { runCatching { URI(it).host }.getOrNull() }

        val defaultTransport = SyncHttpTransport { req ->
            val conn = (URL(req.url).openConnection() as HttpURLConnection).apply {
                requestMethod = req.method
                connectTimeout = 15_000
                readTimeout = 15_000
                doInput = true
                for ((k, v) in req.headers) setRequestProperty(k, v)
                if (req.body != null) {
                    doOutput = true
                }
            }
            try {
                if (req.body != null) {
                    conn.outputStream.use { it.write(req.body) }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
                val bytes = try {
                    stream?.use { it.readBytes() } ?: ByteArray(0)
                } catch (_: IOException) {
                    ByteArray(0)
                }
                SyncHttpResponse(statusCode = code, body = bytes)
            } finally {
                conn.disconnect()
            }
        }
    }
}
