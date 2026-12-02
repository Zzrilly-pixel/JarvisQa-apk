package com.erictech.jarvis.android.voice

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import java.util.concurrent.LinkedBlockingQueue

/** Microphone as 16 kHz 16-bit mono PCM in 100 ms chunks (what Gemini Live takes). Echo cancellation when the phone has it. */
class MicStreamer(private val onChunk: (ByteArray) -> Unit, private val onFail: (String) -> Unit) {
    @Volatile private var running = false
    private var thread: Thread? = null

    @SuppressLint("MissingPermission") // the caller checks RECORD_AUDIO first
    fun start() {
        if (running) return
        val rate = 16000
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) { onFail("This phone can't record 16 kHz audio."); return }
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 6400))
        } catch (e: Exception) { onFail("Couldn't open the microphone: ${e.message}"); return }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); onFail("The microphone is busy or blocked."); return }
        if (AcousticEchoCanceler.isAvailable()) try { AcousticEchoCanceler.create(rec.audioSessionId)?.enabled = true } catch (e: Exception) {}
        if (NoiseSuppressor.isAvailable()) try { NoiseSuppressor.create(rec.audioSessionId)?.enabled = true } catch (e: Exception) {}
        running = true
        thread = Thread {
            val buf = ByteArray(3200)
            try {
                rec.startRecording()
                while (running) {
                    var got = 0
                    while (got < buf.size && running) {
                        val n = rec.read(buf, got, buf.size - got)
                        if (n < 0) { onFail("The microphone stopped (code $n)."); running = false; break }
                        got += n
                    }
                    if (running && got == buf.size) onChunk(buf.copyOf())
                }
            } catch (e: Exception) {
                onFail("Microphone error: ${e.message}")
            } finally {
                try { rec.stop() } catch (e: Exception) {}
                rec.release()
            }
        }.also { it.isDaemon = true; it.name = "jarvis-mic"; it.start() }
    }

    fun stop() { running = false }
}

/** Plays Gemini's 24 kHz PCM voice. [flush] drops what is queued, instantly (the user cut in). */
class PcmPlayer(private val rate: Int = 24000) {
    private val queue = LinkedBlockingQueue<ByteArray>()
    private var track: AudioTrack? = null
    @Volatile private var running = false
    private var thread: Thread? = null

    fun start() {
        if (running) return
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(min, 9600))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = t
        running = true
        t.play()
        thread = Thread {
            while (running) {
                val chunk = try { queue.take() } catch (e: InterruptedException) { break }
                if (chunk.isEmpty()) continue
                try { t.write(chunk, 0, chunk.size) } catch (e: Exception) { break }
            }
        }.also { it.isDaemon = true; it.name = "jarvis-play"; it.start() }
    }

    fun play(pcm: ByteArray) { if (running) queue.offer(pcm) }

    fun flush() {
        queue.clear()
        val t = track ?: return
        try { t.pause(); t.flush(); t.play() } catch (e: Exception) {}
    }

    fun stop() {
        running = false
        queue.clear(); queue.offer(ByteArray(0))
        try { track?.stop() } catch (e: Exception) {}
        try { track?.release() } catch (e: Exception) {}
        track = null
    }
}
