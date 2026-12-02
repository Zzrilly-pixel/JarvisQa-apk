package com.erictech.jarvis.android

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.erictech.jarvis.android.control.PhoneTools
import com.erictech.jarvis.android.core.ClassicAgent
import com.erictech.jarvis.android.core.Hub
import com.erictech.jarvis.android.core.Prefs
import com.erictech.jarvis.android.core.Prompt
import com.erictech.jarvis.android.core.Provider
import com.erictech.jarvis.android.core.ToolCall
import com.erictech.jarvis.android.live.GeminiLive
import com.erictech.jarvis.android.screen.ScreenCapturer
import com.erictech.jarvis.android.ui.MainActivity
import com.erictech.jarvis.android.voice.ClassicVoice
import com.erictech.jarvis.android.voice.MicStreamer
import com.erictech.jarvis.android.voice.PcmPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The live session. One foreground service (so Android lets the microphone and screen capture keep running while you
 * use other apps, and always shows a notification with Pause / Stop) that owns: screen sharing, the Gemini Live voice
 * call, and the turn-by-turn "classic" voice agent. Nothing here starts without an explicit tap in the app.
 */
class JarvisService : Service() {
    companion object {
        const val A_SCREEN_START = "jarvis.screen.start"
        const val A_SCREEN_PAUSE = "jarvis.screen.pause"
        const val A_SCREEN_RESUME = "jarvis.screen.resume"
        const val A_SCREEN_STOP = "jarvis.screen.stop"
        const val A_LIVE_START = "jarvis.live.start"
        const val A_LIVE_STOP = "jarvis.live.stop"
        const val A_LISTEN = "jarvis.listen"          // classic voice: toggles hands-free conversation
        const val A_ASK = "jarvis.ask"                // classic: a typed request
        const val A_SHUSH = "jarvis.shush"            // stop speaking
        const val A_STOP_ALL = "jarvis.stop.all"
        const val X_CODE = "code"
        const val X_DATA = "data"
        const val X_TEXT = "text"
        private const val CHANNEL = "jarvis_live"
        private const val NOTE_ID = 7

        fun send(ctx: Context, action: String, fill: (Intent) -> Unit = {}) {
            val i = Intent(ctx, JarvisService::class.java).setAction(action)
            fill(i)
            // The first start must be startForegroundService; the service promotes itself within seconds.
            ContextCompat.startForegroundService(ctx, i)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var agent: ClassicAgent
    private var voice: ClassicVoice? = null

    // screen
    private var capturer: ScreenCapturer? = null
    private var screenStarting = false
    private var sampler: Job? = null

    // live voice
    private var live: GeminiLive? = null
    private var mic: MicStreamer? = null
    private var player: PcmPlayer? = null
    private val toolJobs = HashMap<String, Job>()

    // classic voice
    private var conversing = false
    private var listening = false
    private var busy = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        agent = ClassicAgent(applicationContext)
        voice = ClassicVoice(this) { Hub.notice(it) }
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Jarvis live session", NotificationManager.IMPORTANCE_LOW))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) { stopSelf(); return START_NOT_STICKY }
        val action = intent.action
        if (action == A_SCREEN_START) screenStarting = true
        promote() // always within seconds of startForegroundService
        when (action) {
            A_SCREEN_START -> startScreen(intent.getIntExtra(X_CODE, 0), intent.getParcelableExtra<Intent>(X_DATA))
            A_SCREEN_PAUSE -> capturer?.let { it.pause(); report("Screen sharing paused") }
            A_SCREEN_RESUME -> capturer?.let { it.resume(); report("Screen sharing on") }
            A_SCREEN_STOP -> stopScreen("Screen sharing stopped")
            A_LIVE_START -> startLive()
            A_LIVE_STOP -> stopLive()
            A_LISTEN -> toggleConversation()
            A_ASK -> intent.getStringExtra(X_TEXT)?.let { handleUserText(it) }
            A_SHUSH -> { voice?.stopSpeaking(); player?.flush() }
            A_STOP_ALL -> stopAll()
        }
        refresh()
        return START_NOT_STICKY // never restart by itself: capture and microphone only ever start from a tap
    }

    override fun onDestroy() {
        stopScreen(null); stopLive(); voice?.shutdown(); voice = null
        scope.cancel()
        Hub.status("off", "off", "")
        super.onDestroy()
    }

    // ------------------------------------------------------------------ foreground + notification
    private fun micInUse() = live != null || listening || conversing
    private fun screenOn() = capturer != null || screenStarting

    private fun promote() {
        val n = notification()
        if (Build.VERSION.SDK_INT >= 29) {
            var type = 0
            if (screenOn()) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (micInUse() && Build.VERSION.SDK_INT >= 30) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (type == 0) type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            startForeground(NOTE_ID, n, type)
        } else startForeground(NOTE_ID, n)
    }

    private fun action(code: Int, label: String, action: String): NotificationCompat.Action {
        val pi = PendingIntent.getService(this, code, Intent(this, JarvisService::class.java).setAction(action), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Action(0, label, pi)
    }

    private fun notification(): Notification {
        val sharing = capturer != null
        val paused = capturer?.isPaused == true
        val title = when {
            sharing && !paused && live != null -> "Jarvis is live: sharing your screen and listening"
            sharing && !paused -> "Jarvis can see your screen"
            sharing -> "Screen sharing is paused"
            live != null -> "Jarvis is listening (live voice)"
            conversing -> "Jarvis is in conversation"
            else -> "Jarvis is working"
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify).setContentTitle(title).setContentText("Tap to open. Stop any time.")
            .setOngoing(true).setContentIntent(open).setPriority(NotificationCompat.PRIORITY_LOW)
        if (sharing) b.addAction(if (paused) action(1, "Resume", A_SCREEN_RESUME) else action(2, "Pause", A_SCREEN_PAUSE))
        b.addAction(action(3, "Stop all", A_STOP_ALL))
        return b.build()
    }

    private fun refresh() {
        if (!micInUse() && !screenOn() && !busy) {
            stopForeground(true); stopSelf(); return
        }
        promote()
    }

    private fun report(detail: String = "") {
        val voiceState = when {
            live != null -> "live:" + (live?.state ?: "connecting")
            busy -> "thinking"
            voice?.isSpeaking == true -> "speaking"
            listening -> "listening"
            conversing -> "listening"
            else -> "off"
        }
        val screen = when { capturer == null -> "off"; capturer?.isPaused == true -> "paused"; else -> "active" }
        Hub.status(voiceState, screen, detail)
        (getSystemService(NotificationManager::class.java)).notify(NOTE_ID, notification())
    }

    private fun hasMic() = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------ screen sharing
    private fun startScreen(code: Int, data: Intent?) {
        if (capturer != null) { screenStarting = false; return }
        if (data == null || code == 0) { screenStarting = false; Hub.notice("Screen sharing wasn't allowed."); return }
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mpm.getMediaProjection(code, data)
            capturer = ScreenCapturer(this, projection, Prefs.frameMaxDim, Prefs.jpegQuality) {
                scope.launch { stopScreen("Android ended screen sharing"); refresh() }
            }
            screenStarting = false
            report("Screen sharing on. Jarvis only sees the screen while this notification is showing.")
            startSampler()
        } catch (e: Exception) {
            screenStarting = false; capturer = null
            Hub.notice("Couldn't start screen capture: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun stopScreen(why: String?) {
        sampler?.cancel(); sampler = null
        capturer?.stop(); capturer = null
        screenStarting = false
        if (why != null) report(why)
    }

    /** Sends a frame to the live call only when the screen changed; backs off while nothing changes. */
    private fun startSampler() {
        sampler?.cancel()
        sampler = scope.launch(Dispatchers.Default) {
            var idle = 0
            while (isActive) {
                val every = Prefs.frameIntervalMs
                delay(if (idle > 3) (every * 2).coerceAtMost(8000L) else every)
                val c = capturer ?: break
                val l = live
                if (c.isPaused || l == null || l.state == "connecting" || l.state == "closed") continue
                val f = c.nextChangedFrame()
                if (f != null) { l.pushImage(f); idle = 0 } else idle++
            }
        }
    }

    // ------------------------------------------------------------------ Gemini Live
    private fun startLive() {
        if (live != null) return
        val key = Prefs.apiKey(Provider.GEMINI)
        if (key.isBlank()) { Hub.notice("Live voice needs a Gemini API key (free from Google AI Studio). Add it in Settings."); return }
        if (!hasMic()) { Hub.notice("Allow the microphone first."); return }
        val p = PcmPlayer().also { it.start() }
        player = p
        val l = GeminiLive(
            key = { Prefs.apiKey(Provider.GEMINI) }, model = Prefs.liveModel, voice = Prefs.liveVoice,
            systemInstruction = { Prompt.system(capturer != null, live = true) },
            tools = PhoneTools.declarations,
            listener = object : GeminiLive.Listener {
                override fun onState(state: String) { scope.launch { report(); if (state == "closed") { stopLive(); refresh() } } }
                override fun onTurn() {
                    // the user started talking: make sure Gemini has a fresh look at the screen
                    val c = capturer
                    if (c != null && !c.isPaused) scope.launch(Dispatchers.Default) { c.nextChangedFrame()?.let { live?.pushImage(it) } }
                }
                override fun onCaption(who: String, text: String, done: Boolean) = Hub.caption(who, text, done)
                override fun onAudio(pcm: ByteArray) { player?.play(pcm) }
                override fun onInterrupted() { player?.flush() }
                override fun onToolCalls(calls: List<ToolCall>) { scope.launch { runLiveTools(calls) } }
                override fun onToolCancel(ids: List<String>) { ids.forEach { toolJobs.remove(it)?.cancel() } }
                override fun onError(reason: String, message: String) {
                    scope.launch {
                        Hub.notice(when (reason) {
                            "key" -> "Gemini rejected the key (or this key can't use Live). Check it in Settings."
                            "quota" -> "Gemini's free allowance is used up for now. Try later, or use classic voice."
                            "model" -> message
                            else -> "Live call ended: $message"
                        })
                        stopLive(); refresh()
                    }
                }
            },
        )
        live = l
        val m = MicStreamer({ pcm -> l.pushAudio(pcm) }) { msg -> scope.launch { Hub.notice(msg); stopLive(); refresh() } }
        mic = m
        m.start()
        l.start()
        startSampler()
        promote(); report("Connecting to Gemini Live...")
    }

    private fun runLiveTools(calls: List<ToolCall>) {
        val l = live ?: return
        val job = scope.launch {
            val results = calls.map { c ->
                Hub.notice("Jarvis: ${c.name}")
                val r = try { PhoneTools.run(applicationContext, c.name, c.args) } catch (e: Exception) { "Tool error: ${e.message}" }
                Triple(c.id, c.name, r)
            }
            calls.forEach { toolJobs.remove(it.id) }
            l.respond(results)
        }
        calls.forEach { toolJobs[it.id] = job }
    }

    private fun stopLive() {
        toolJobs.values.forEach { it.cancel() }; toolJobs.clear()
        mic?.stop(); mic = null
        live?.stop(); live = null
        player?.stop(); player = null
        if (capturer == null) { sampler?.cancel(); sampler = null }
        report()
    }

    // ------------------------------------------------------------------ classic voice
    private fun toggleConversation() {
        if (conversing) { conversing = false; listening = false; voice?.stopListening(); voice?.stopSpeaking(); report("Stopped listening"); return }
        if (!hasMic()) { Hub.notice("Allow the microphone first."); return }
        if (live != null) { Hub.notice("Live voice is already listening. Stop it first to use classic voice."); return }
        voice?.stopSpeaking()
        conversing = true
        promote(); listenOnce()
    }

    private fun listenOnce() {
        val v = voice ?: return
        if (!conversing) return
        listening = true; report("Listening...")
        v.listen(
            result = { text ->
                listening = false
                if (text == null) { conversing = false; report("I didn't hear anything. Tap the mic to try again."); refresh() }
                else handleUserText(text)
            },
            error = { msg -> listening = false; conversing = false; Hub.notice(msg); report(); refresh() },
        )
    }

    private fun handleUserText(text: String) {
        if (busy) { Hub.notice("One moment, I'm still working on the last request."); return }
        voice?.stopSpeaking()
        Hub.caption("user", text, true)
        busy = true; report("Thinking...")
        scope.launch {
            val frame = capturer?.takeIf { !it.isPaused }?.let { c -> kotlinx.coroutines.withContext(Dispatchers.Default) { c.latestJpeg() } }
            val answer = agent.ask(text, frame) { step -> Hub.notice("Jarvis: $step") }
            busy = false
            Hub.caption("jarvis", answer, true)
            if (voice == null) return@launch
            report("Speaking...")
            voice?.speak(answer) {
                report()
                if (conversing && Prefs.conversationMode) listenOnce() else { conversing = false; refresh() }
            }
        }
    }

    // ------------------------------------------------------------------ everything off
    private fun stopAll() {
        conversing = false; listening = false
        voice?.stopListening(); voice?.stopSpeaking()
        stopLive(); stopScreen("Stopped")
        agent.reset()
    }
}
