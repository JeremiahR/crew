package com.hudack.crew.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Phone-side audio for the voice supervisor:
 * - Captures 16 kHz mono 16-bit PCM in 100 ms chunks (3,200 bytes) with hardware AEC/NS.
 * - Plays 24 kHz mono 16-bit PCM queued in order, with instant flush on barge-in.
 * - Handles Android audio focus interruptions (phone calls, other media).
 *
 * Callbacks are posted on the main thread.
 */
class VoiceAudio(private val context: Context) {
    var onChunk: ((ByteArray) -> Unit)? = null
    var onSpeech: (() -> Unit)? = null
    var onPlaying: ((Boolean) -> Unit)? = null
    var onInterrupted: ((Boolean) -> Unit)? = null
    var onProblem: ((String) -> Unit)? = null

    @Volatile
    var inputDescription: String = "\u2013"
        private set
    @Volatile
    var level: Double = 0.0
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val running = AtomicBoolean(false)
    private val playGeneration = AtomicInteger(0)
    private val playQueue = LinkedBlockingQueue<PlayItem>()

    private var record: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var track: AudioTrack? = null
    private var recordThread: Thread? = null
    private var playThread: Thread? = null
    private var focusRequest: AudioFocusRequest? = null
    private var previousAudioMode: Int = AudioManager.MODE_NORMAL
    private var playingState = false

    private data class PlayItem(val generation: Int, val pcm: ByteArray)

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                flush()
                mainHandler.post { onInterrupted?.invoke(true) }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                mainHandler.post { onInterrupted?.invoke(false) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (!running.compareAndSet(false, true)) return
        try {
            configureAudioSession()
            startRecorder()
            startPlayer()
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        playGeneration.incrementAndGet()
        playQueue.clear()

        recordThread?.interrupt()
        recordThread = null
        playThread?.interrupt()
        playThread = null

        runCatching { aec?.release() }
        aec = null
        runCatching { ns?.release() }
        ns = null
        runCatching {
            record?.stop()
            record?.release()
        }
        record = null

        runCatching {
            track?.pause()
            track?.flush()
            track?.stop()
            track?.release()
        }
        track = null

        if (playingState) {
            playingState = false
            mainHandler.post { onPlaying?.invoke(false) }
        }
        releaseAudioSession()
    }

    fun play(pcm: ByteArray) {
        if (!running.get() || pcm.isEmpty()) return
        playQueue.offer(PlayItem(playGeneration.get(), pcm))
    }

    fun flush() {
        playGeneration.incrementAndGet()
        playQueue.clear()
        runCatching {
            track?.pause()
            track?.flush()
            if (running.get()) track?.play()
        }
        if (playingState) {
            playingState = false
            mainHandler.post { onPlaying?.invoke(false) }
        }
    }

    private fun configureAudioSession() {
        previousAudioMode = audioManager.mode
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener(focusListener)
            .build()
        focusRequest = req
        audioManager.requestAudioFocus(req)
    }

    private fun releaseAudioSession() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        focusRequest = null
        audioManager.mode = previousAudioMode
    }

    @SuppressLint("MissingPermission")
    private fun startRecorder() {
        val minBuf = AudioRecord.getMinBufferSize(
            INPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        require(minBuf > 0) { "There's no microphone to listen with." }
        val bufSize = max(minBuf * 2, CHUNK_BYTES * 2)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            INPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufSize,
        )
        require(rec.state == AudioRecord.STATE_INITIALIZED) { "The microphone couldn't start." }
        record = rec

        if (AcousticEchoCanceler.isAvailable()) {
            aec = runCatching {
                AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
            }.getOrNull()
        }
        if (NoiseSuppressor.isAvailable()) {
            ns = runCatching {
                NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
            }.getOrNull()
        }

        inputDescription = "${INPUT_SAMPLE_RATE / 1000} kHz 1 ch"
        rec.startRecording()

        recordThread = Thread({
            val chunk = ByteArray(CHUNK_BYTES)
            var filled = 0
            while (running.get()) {
                val read = rec.read(chunk, filled, CHUNK_BYTES - filled)
                if (read < 0) {
                    if (running.get()) {
                        mainHandler.post { onProblem?.invoke("Microphone read failed ($read).") }
                    }
                    break
                }
                filled += read
                if (filled >= CHUNK_BYTES) {
                    val piece = chunk.copyOf()
                    filled = 0
                    val rms = computeRms(piece)
                    level = rms
                    mainHandler.post {
                        if (!running.get()) return@post
                        if (rms > SPEECH_RMS_THRESHOLD) onSpeech?.invoke()
                        onChunk?.invoke(piece)
                    }
                }
            }
        }, "crew-voice-record").apply {
            isDaemon = true
            start()
        }
    }

    private fun startPlayer() {
        val minBuf = AudioTrack.getMinBufferSize(
            OUTPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufSize = max(minBuf * 2, OUTPUT_SAMPLE_RATE * 2 / 5) // >= 200 ms
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(OUTPUT_SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        val t = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bufSize)
            .build()
        t.play()
        track = t

        playThread = Thread({
            while (running.get()) {
                val item = try {
                    playQueue.poll(180, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                }
                if (item == null) {
                    if (playingState) {
                        playingState = false
                        mainHandler.post { onPlaying?.invoke(false) }
                    }
                    continue
                }
                if (item.generation != playGeneration.get()) continue
                if (!playingState) {
                    playingState = true
                    mainHandler.post { onPlaying?.invoke(true) }
                }
                val audioTrack = track ?: break
                var offset = 0
                while (offset < item.pcm.size && running.get() && item.generation == playGeneration.get()) {
                    val written = audioTrack.write(item.pcm, offset, item.pcm.size - offset)
                    if (written <= 0) break
                    offset += written
                }
            }
        }, "crew-voice-play").apply {
            isDaemon = true
            start()
        }
    }

    companion object {
        const val INPUT_SAMPLE_RATE = 16_000
        const val OUTPUT_SAMPLE_RATE = 24_000
        /** 100 ms of 16 kHz mono 16-bit PCM. */
        const val CHUNK_BYTES = 3_200
        private const val SPEECH_RMS_THRESHOLD = 0.03

        fun computeRms(pcm: ByteArray): Double {
            val count = pcm.size / 2
            if (count == 0) return 0.0
            var sum = 0.0
            for (i in 0 until count) {
                val lo = pcm[i * 2].toInt() and 0xff
                val hi = pcm[i * 2 + 1].toInt()
                val sample = ((hi shl 8) or lo).toShort().toDouble() / 32768.0
                sum += sample * sample
            }
            return sqrt(sum / count)
        }
    }
}
