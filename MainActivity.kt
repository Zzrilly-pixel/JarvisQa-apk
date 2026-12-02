package com.erictech.jarvis.android.ui

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.erictech.jarvis.android.JarvisService
import com.erictech.jarvis.android.control.JarvisAccessibilityService
import com.erictech.jarvis.android.control.PhoneTools
import com.erictech.jarvis.android.core.History
import com.erictech.jarvis.android.core.Hub
import com.erictech.jarvis.android.core.Prefs

class MainActivity : AppCompatActivity(), Hub.Listener {
    private lateinit var orb: OrbView
    private lateinit var status: TextView
    private lateinit var screenLine: TextView
    private lateinit var banner: TextView
    private lateinit var transcript: TextView
    private lateinit var scroll: ScrollView
    private lateinit var talk: Button
    private lateinit var liveVoice: Button
    private lateinit var liveScreen: Button
    private lateinit var pause: Button
    private lateinit var input: EditText

    private val committed = StringBuilder()
    private var liveUser = ""
    private var liveJarvis = ""
    private var voiceState = "off"
    private var screenState = "off"
    private var pendingAfterMic: (() -> Unit)? = null

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val next = pendingAfterMic; pendingAfterMic = null
        if (ok) next?.invoke() else toast("Jarvis needs the microphone to listen. You can still type.")
    }
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val capture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == RESULT_OK && data != null) {
            JarvisService.send(this, JarvisService.A_SCREEN_START) { it.putExtra(JarvisService.X_CODE, r.resultCode).putExtra(JarvisService.X_DATA, data) }
        } else toast("Screen sharing wasn't allowed.")
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; setOnClickListener { onClick() }
        setTextColor(Color.WHITE); setBackgroundColor(Color.parseColor("#12324A")); textSize = 15f
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(12)) }

        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(this).apply { text = "J.A.R.V.I.S"; textSize = 20f; setTextColor(Color.parseColor("#2EC4FF")); letterSpacing = 0.2f }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(button("Settings") { startActivity(Intent(this, SettingsActivity::class.java)) })
        root.addView(header)

        orb = OrbView(this)
        root.addView(orb, LinearLayout.LayoutParams(-1, dp(150)))
        status = TextView(this).apply { gravity = Gravity.CENTER; textSize = 16f; setTextColor(Color.WHITE); text = "Ready" }
        root.addView(status)
        screenLine = TextView(this).apply { gravity = Gravity.CENTER; textSize = 13f; text = "Screen: not shared" }
        root.addView(screenLine)
        banner = TextView(this).apply { textSize = 13f; setPadding(dp(8), dp(6), dp(8), dp(6)); setTextColor(Color.parseColor("#FFC24B")); visibility = android.view.View.GONE }
        root.addView(banner)

        transcript = TextView(this).apply { textSize = 15f; setTextColor(Color.parseColor("#D8F3FF")); setTextIsSelectable(true); setPadding(dp(4), dp(8), dp(4), dp(8)) }
        scroll = ScrollView(this).apply { addView(transcript) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        talk = button("Talk") { onTalk() }
        liveVoice = button("Live voice") { onLiveVoice() }
        row1.addView(talk, LinearLayout.LayoutParams(0, -2, 1f)); row1.addView(liveVoice, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(row1)
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        liveScreen = button("Start Live Screen") { onLiveScreen() }
        pause = button("Pause") { onPause2() }
        row2.addView(liveScreen, LinearLayout.LayoutParams(0, -2, 2f)); row2.addView(pause, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(row2)
        val row3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        input = EditText(this).apply {
            hint = "Or type a request"; setHintTextColor(Color.GRAY); setTextColor(Color.WHITE); maxLines = 3
            imeOptions = EditorInfo.IME_ACTION_SEND; setOnEditorActionListener { _, a, _ -> if (a == EditorInfo.IME_ACTION_SEND) { send(); true } else false }
        }
        row3.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        row3.addView(button("Send") { send() })
        root.addView(row3)
        root.addView(button("Stop everything") { JarvisService.send(this, JarvisService.A_STOP_ALL) }.apply { setBackgroundColor(Color.parseColor("#6B1D1D")) })
        setContentView(root)

        History.load(30).forEach { committed.append(if (it.who == "user") "You: " else "Jarvis: ").append(it.text).append("\n\n") }
        render()
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onStart() { super.onStart(); Hub.add(this) }
    override fun onStop() { Hub.remove(this); super.onStop() }
    override fun onResume() { super.onResume(); refreshBanner() }

    // ------------------------------------------------------------ actions
    private fun needMic(then: () -> Unit) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) then()
        else { pendingAfterMic = then; micPermission.launch(Manifest.permission.RECORD_AUDIO) }
    }

    private fun onTalk() = needMic { JarvisService.send(this, JarvisService.A_LISTEN) }

    private fun onLiveVoice() {
        if (voiceState.startsWith("live:")) JarvisService.send(this, JarvisService.A_LIVE_STOP)
        else needMic { JarvisService.send(this, JarvisService.A_LIVE_START) }
    }

    private fun onLiveScreen() {
        if (screenState != "off") { JarvisService.send(this, JarvisService.A_SCREEN_STOP); return }
        AlertDialog.Builder(this)
            .setTitle("Share your screen with Jarvis?")
            .setMessage("Jarvis will see everything on your screen, including notifications and private content, until you stop. Pictures of it are sent to ${Prefs.provider.label} (or Gemini Live) to answer you. Android will show its own screen-capture prompt next, and a notification stays visible while sharing.")
            .setPositiveButton("Continue") { _, _ ->
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                capture.launch(mpm.createScreenCaptureIntent())
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun onPause2() {
        JarvisService.send(this, if (screenState == "paused") JarvisService.A_SCREEN_RESUME else JarvisService.A_SCREEN_PAUSE)
    }

    private fun send() {
        val t = input.text.toString().trim()
        if (t.isEmpty()) return
        input.setText("")
        JarvisService.send(this, JarvisService.A_ASK) { it.putExtra(JarvisService.X_TEXT, t) }
    }

    // ------------------------------------------------------------ Hub.Listener
    override fun onStatus(voice: String, screen: String, detail: String) {
        voiceState = voice; screenState = screen
        orb.setState(voice)
        status.text = when {
            detail.isNotEmpty() -> detail
            voice == "listening" -> "Listening..."
            voice == "thinking" -> "Thinking..."
            voice == "speaking" -> "Speaking (tap Talk to interrupt)"
            voice == "live:connecting" -> "Connecting to Gemini Live..."
            voice == "live:listening" -> "Live: listening"
            voice == "live:speaking" -> "Live: speaking (you can cut in)"
            voice == "live:thinking" -> "Live: thinking"
            else -> "Ready"
        }
        screenLine.text = when (screen) {
            "active" -> "Screen: SHARING (notification shows while on)"
            "paused" -> "Screen: sharing paused"
            else -> "Screen: not shared"
        }
        screenLine.setTextColor(if (screen == "active") Color.parseColor("#FF6B6B") else Color.parseColor("#8FB4C7"))
        liveScreen.text = if (screen == "off") "Start Live Screen" else "Stop Live Screen"
        pause.text = if (screen == "paused") "Resume" else "Pause"
        pause.isEnabled = screen != "off"
        liveVoice.text = if (voice.startsWith("live:")) "Stop live voice" else "Live voice"
        talk.text = if (voice == "listening" || voice == "speaking") "Stop / interrupt" else "Talk"
    }

    override fun onCaption(who: String, text: String, done: Boolean) {
        if (done) {
            committed.append(if (who == "user") "You: " else "Jarvis: ").append(text).append("\n\n")
            if (who == "user") liveUser = "" else liveJarvis = ""
        } else if (who == "user") liveUser = text else liveJarvis = text
        render()
    }

    override fun onNotice(text: String) { toast(text); refreshBanner() }

    private fun render() {
        val sb = StringBuilder(committed)
        if (liveUser.isNotEmpty()) sb.append("You: ").append(liveUser).append("\n\n")
        if (liveJarvis.isNotEmpty()) sb.append("Jarvis: ").append(liveJarvis).append("\n\n")
        transcript.text = sb
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun refreshBanner() {
        val p = Prefs.provider
        val msg: String?
        var action: (() -> Unit)? = null
        when {
            Prefs.secretError != null -> msg = Prefs.secretError
            !Prefs.hasKey(p) -> { msg = "No ${p.label} API key yet. Tap here to add one."; action = { startActivity(Intent(this, SettingsActivity::class.java)) } }
            Prefs.allowActions && !JarvisAccessibilityService.enabled() -> {
                msg = "Phone control is allowed but Android's Accessibility service for Jarvis is off. Tap to turn it on."
                action = { startActivity(PhoneTools.accessibilitySettingsIntent()) }
            }
            !Prefs.allowActions -> { msg = "Phone control is off: Jarvis can talk and see, but won't tap or type. Tap to change."; action = { startActivity(Intent(this, SettingsActivity::class.java)) } }
            else -> msg = null
        }
        banner.visibility = if (msg == null) android.view.View.GONE else android.view.View.VISIBLE
        banner.text = msg ?: ""
        banner.setOnClickListener { action?.invoke() }
    }
}
