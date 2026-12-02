package com.erictech.jarvis.android.live

import android.util.Base64
import com.erictech.jarvis.android.core.Http
import com.erictech.jarvis.android.core.ToolCall
import com.erictech.jarvis.android.core.ToolDecl
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.Request
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

/**
 * One Gemini Live call: speech to speech over one open WebSocket with the user's own AI Studio key. Mic audio goes in
 * as 16 kHz PCM, the voice comes back as 24 kHz PCM, and Gemini's own voice-activity detection decides when you've
 * stopped and when you cut in. Port of showcase/tauri/sidecar/live.mjs (same events, same session-resumption logic:
 * calls outlive Google's session limit by reconnecting with the last handle after a goAway or a drop).
 */
class GeminiLive(
    private val key: () -> String,
    private val model: String,
    private val voice: String,
    private val systemInstruction: () -> String,
    private val tools: List<ToolDecl>,
    private val listener: Listener,
) {
    interface Listener {
        fun onState(state: String)               // connecting | listening | thinking | speaking | closed
        fun onTurn()                             // the user's new turn started
        fun onCaption(who: String, text: String, done: Boolean)
        fun onAudio(pcm: ByteArray)
        fun onInterrupted()                      // the user cut in: stop playback now
        fun onToolCalls(calls: List<ToolCall>)
        fun onToolCancel(ids: List<String>)
        fun onError(reason: String, message: String) // key | quota | network | dropped | model
    }

    companion object {
        const val IN_RATE = 16000
        private const val RETRIES = 3
        private const val URL = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContent?key="
    }

    private val lock = Any()
    private var ws: WebSocket? = null
    private var gen = 0
    private var handle: String? = null
    private var stopped = true
    private var setupDone = false
    private var tries = 0
    private var turn = 0
    private var audioOut = false
    private var heard = StringBuilder()
    private var said = StringBuilder()
    private var userTurn = true
    var state = "closed"
        private set

    private fun setState(s: String) { if (state != s) { state = s; listener.onState(s) } }

    private fun hangUp() {
        stopped = true; gen++; setupDone = false
        try { ws?.close(1000, "bye") } catch (e: Exception) {}
        ws = null
    }

    private fun fail(reason: String, message: String) {
        synchronized(lock) { hangUp() }
        listener.onError(reason, message)
        setState("closed")
    }

    private fun endTurn() {
        if (heard.isNotEmpty()) listener.onCaption("user", heard.toString(), true)
        if (said.isNotEmpty()) listener.onCaption("jarvis", said.toString(), true)
        heard = StringBuilder(); said = StringBuilder(); audioOut = false; turn++; userTurn = true
    }

    private fun setup(): JSONObject {
        val gc = JSONObject().put("responseModalities", JSONArray().put("AUDIO"))
        if (voice.isNotBlank()) gc.put("speechConfig", JSONObject().put("voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice))))
        val s = JSONObject()
            .put("model", "models/$model")
            .put("generationConfig", gc)
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction()))))
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put("contextWindowCompression", JSONObject().put("slidingWindow", JSONObject()))
            .put("sessionResumption", handle?.let { JSONObject().put("handle", it) } ?: JSONObject())
            .put("realtimeInputConfig", JSONObject().put("automaticActivityDetection", JSONObject().put("disabled", false)))
        if (tools.isNotEmpty()) {
            val decls = JSONArray()
            tools.forEach { decls.put(JSONObject().put("name", it.name).put("description", it.description).put("parameters", it.params)) }
            s.put("tools", JSONArray().put(JSONObject().put("functionDeclarations", decls)))
        }
        return JSONObject().put("setup", s)
    }

    private fun onEvent(e: LiveEvent) {
        when (e) {
            is LiveEvent.SetupComplete -> { setupDone = true; setState("listening") }
            is LiveEvent.Resume -> handle = e.handle
            is LiveEvent.GoAway -> if (handle != null) open(true)
            is LiveEvent.ToolCalls -> { setState("thinking"); listener.onToolCalls(e.calls) }
            is LiveEvent.ToolCancel -> listener.onToolCancel(e.ids)
            is LiveEvent.Interrupted -> {
                listener.onInterrupted()
                audioOut = false; said = StringBuilder(); turn++
                setState("listening")
            }
            is LiveEvent.InputText -> {
                if (userTurn) { userTurn = false; listener.onTurn() }
                heard.append(e.text)
                listener.onCaption("user", heard.toString(), false)
            }
            is LiveEvent.Audio -> { audioOut = true; setState("speaking"); listener.onAudio(e.pcm) }
            is LiveEvent.ModelOutput -> if (state == "listening") setState("thinking")
            is LiveEvent.OutputText -> {
                said.append(e.text)
                listener.onCaption("jarvis", said.toString(), false)
            }
            is LiveEvent.TurnComplete -> { endTurn(); setState("listening") }
        }
    }

    private fun onMessage(g: Int, text: String) {
        synchronized(lock) {
            if (g != gen || stopped) return
            tries = 0
            LiveParser.parse(text).forEach { onEvent(it) }
        }
    }

    private fun onClosed(g: Int, ready: Boolean, reason: String?, code: Int) {
        val why = LiveParser.reasonFor(reason)
        val resume: Boolean
        synchronized(lock) {
            if (g != gen || stopped) return
            resume = why == null && ready && handle != null
        }
        when {
            why != null -> fail(why, reason ?: why)
            resume -> open(true)
            else -> fail("dropped", if (!reason.isNullOrBlank()) reason else "The Live call closed (code $code).")
        }
    }

    /** Opens a connection (a resumption when resuming); the one before it is hung up and ignored from then on. */
    private fun open(resuming: Boolean) {
        val g: Int
        synchronized(lock) {
            if (resuming && ++tries > RETRIES) { fail("dropped", "The Live call kept dropping."); return }
            g = ++gen
            val old = ws
            ws = null; setupDone = false
            try { old?.close(1000, "reconnect") } catch (e: Exception) {}
        }
        if (!resuming) setState("connecting")
        val k = key()
        if (k.isBlank()) { fail("key", "No Gemini key: add one in Settings."); return }
        val req = Request.Builder().url(URL + k).build()
        var opened = false
        val socket = Http.client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened = true
                synchronized(lock) { if (g == gen && !stopped) webSocket.send(setup().toString()) }
            }
            override fun onMessage(webSocket: WebSocket, text: String) = this@GeminiLive.onMessage(g, text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = this@GeminiLive.onMessage(g, bytes.utf8())
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = this@GeminiLive.onClosed(g, opened, reason, code)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val http = response?.code
                val reason = when {
                    http == 400 || http == 401 || http == 403 -> "API key not valid or not allowed ($http)"
                    http == 404 -> "Live model not found (404). Check the Live model name in Settings."
                    http == 429 -> "quota exceeded (429)"
                    else -> t.message
                }
                if (!opened) {
                    synchronized(lock) { if (g != gen || stopped) return }
                    fail(LiveParser.reasonFor(reason) ?: if (http == 404) "model" else "network", reason ?: "Couldn't reach Gemini.")
                } else this@GeminiLive.onClosed(g, true, reason, 0)
            }
        })
        synchronized(lock) { if (g == gen && !stopped) ws = socket else socket.cancel() }
    }

    fun start() {
        synchronized(lock) {
            if (!stopped) return
            stopped = false; handle = null; tries = 0; userTurn = true
            heard = StringBuilder(); said = StringBuilder()
        }
        open(false)
    }

    fun stop() {
        synchronized(lock) { if (stopped) return; hangUp() }
        setState("closed")
    }

    private fun send(o: JSONObject) {
        synchronized(lock) { if (!stopped && setupDone) ws?.send(o.toString()) }
    }

    /** Mic audio: 16 kHz 16-bit mono PCM. */
    fun pushAudio(pcm: ByteArray) = send(JSONObject().put("realtimeInput", JSONObject().put("audio",
        JSONObject().put("data", Base64.encodeToString(pcm, Base64.NO_WRAP)).put("mimeType", "audio/pcm;rate=$IN_RATE"))))

    /** One picture of the screen into the call. */
    fun pushImage(jpeg: ByteArray) = send(JSONObject().put("realtimeInput", JSONObject().put("video",
        JSONObject().put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP)).put("mimeType", "image/jpeg"))))

    fun pushNote(text: String) = send(JSONObject().put("realtimeInput", JSONObject().put("text", text)))

    /** Tool results: (id, name, result text). */
    fun respond(results: List<Triple<String, String, String>>) {
        val arr = JSONArray()
        results.forEach { (id, name, r) -> arr.put(JSONObject().put("id", id).put("name", name).put("response", JSONObject().put("result", r))) }
        send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", arr)))
    }
}
