package com.hudack.crew.voice

import com.hudack.crew.kit.voice.GeminiLive
import com.hudack.crew.kit.voice.VoiceSocket
import com.hudack.crew.kit.voice.VoiceTextClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * WebSocket to Gemini Live over OkHttp. Sends JSON in text frames and accepts
 * replies in both binary and text frames (Gemini Live sends JSON in binary frames).
 */
class GeminiSocket(private val apiKey: String) : VoiceSocket {
    private val finished = AtomicBoolean(false)
    @Volatile
    private var socket: WebSocket? = null
    @Volatile
    private var onMessageCb: ((ByteArray) -> Unit)? = null
    @Volatile
    private var onCloseCb: ((Int?, String?) -> Unit)? = null

    override fun open(onMessage: (ByteArray) -> Unit, onClose: (Int?, String?) -> Unit) {
        onMessageCb = onMessage
        onCloseCb = onClose
        val request = Request.Builder()
            .url(GeminiLive.URL)
            .header(GeminiLive.KEY_HEADER, apiKey)
            .build()
        socket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (!finished.get()) onMessageCb?.invoke(bytes.toByteArray())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (!finished.get()) onMessageCb?.invoke(text.toByteArray(StandardCharsets.UTF_8))
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                    finish(code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    finish(code, reason)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val code = response?.code
                    val reason = when {
                        code == 401 || code == 403 -> "API key not accepted (HTTP $code)"
                        code != null && code >= 400 -> "HTTP $code"
                        else -> t.message ?: t.toString()
                    }
                    finish(null, reason)
                }
            },
        )
    }

    override fun send(text: String) {
        if (!finished.get()) {
            socket?.send(text)
        }
    }

    override fun close() {
        finished.set(true)
        socket?.close(1000, null)
        socket = null
    }

    private fun finish(code: Int?, reason: String?) {
        if (!finished.compareAndSet(false, true)) return
        socket = null
        onCloseCb?.invoke(code, reason)
    }

    companion object {
        private val client = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}

/**
 * Fast streaming SSE client for Gemini `streamGenerateContent` (typed mode & stateless TTS).
 * Reuses a single OkHttpClient so HTTP/2 + TLS connections stay warm across turns.
 */
class GeminiTextClient(private val endpointUrl: String = GeminiLive.TEXT_URL) : VoiceTextClient {
    private val warmLock = Any()
    private var lastWarmUpMs = 0L

    override fun warmUp() {
        val now = System.currentTimeMillis()
        val due = synchronized(warmLock) {
            if (now - lastWarmUpMs >= 20_000L) {
                lastWarmUpMs = now
                true
            } else {
                false
            }
        }
        if (!due) return
        val hostUrl = runCatching {
            val uri = java.net.URI(endpointUrl)
            "${uri.scheme}://${uri.authority}/"
        }.getOrNull() ?: return
        val req = Request.Builder().url(hostUrl).head().build()
        textHttpClient.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) { response.close() }
        })
    }

    override fun stream(
        apiKey: String,
        body: JsonObject,
        onEvent: (JsonObject) -> Unit,
        onComplete: (Result<Unit>) -> Unit,
    ): () -> Unit {
        val cancelled = AtomicBoolean(false)
        val requestBody = body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder()
            .url(endpointUrl)
            .header(GeminiLive.KEY_HEADER, apiKey)
            .header("Content-Type", "application/json")
            .post(requestBody)
            .build()

        val call = textHttpClient.newCall(request)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!cancelled.get()) {
                    onComplete(Result.failure(Exception("Gemini request failed: ${e.message ?: e}")))
                }
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { res ->
                    if (!res.isSuccessful) {
                        val errText = runCatching { res.body?.string()?.take(8192) ?: "" }.getOrDefault("")
                        val msg = when {
                            res.code == 401 || res.code == 403 ->
                                "Gemini didn't accept the API key. Check it in Settings."
                            else -> {
                                val parsed = runCatching {
                                    GeminiLive.json.parseToJsonElement(errText) as? JsonObject
                                }.getOrNull()
                                val detail = (parsed?.get("error") as? JsonObject)
                                    ?.get("message")?.jsonPrimitive?.content
                                if (!detail.isNullOrEmpty()) {
                                    "Gemini request failed: $detail"
                                } else {
                                    "Gemini request failed (HTTP ${res.code})."
                                }
                            }
                        }
                        if (!cancelled.get()) onComplete(Result.failure(Exception(msg)))
                        return
                    }
                    val source = res.body?.source()
                    if (source == null) {
                        if (!cancelled.get()) onComplete(Result.success(Unit))
                        return
                    }
                    try {
                        while (!cancelled.get() && !source.exhausted()) {
                            val line = source.readUtf8Line() ?: break
                            val trimmed = line.trim()
                            if (!trimmed.startsWith("data:")) continue
                            val payload = trimmed.removePrefix("data:").trim()
                            if (payload.isEmpty() || payload == "[DONE]") continue
                            val event = runCatching {
                                GeminiLive.json.parseToJsonElement(payload) as? JsonObject
                            }.getOrNull()
                            if (event != null && !cancelled.get()) {
                                onEvent(event)
                            }
                        }
                        if (!cancelled.get()) onComplete(Result.success(Unit))
                    } catch (e: Exception) {
                        if (!cancelled.get()) {
                            onComplete(Result.failure(Exception("Gemini request failed: ${e.message ?: e}")))
                        }
                    }
                }
            }
        })

        return {
            cancelled.set(true)
            call.cancel()
        }
    }

    companion object {
        private val textHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }
}
