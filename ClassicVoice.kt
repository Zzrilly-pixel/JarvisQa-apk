package com.erictech.jarvis.android.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.erictech.jarvis.android.core.Prefs
import java.util.Locale

/**
 * Turn-by-turn voice: Android's SpeechRecognizer in, Android's TextToSpeech out. This is NOT full duplex: it listens,
 * then thinks, then speaks. You can cut it off by tapping the mic (that stops the speech and starts listening), but
 * it can't hear you while it talks. Real barge-in only exists in Live mode (Gemini Live with echo cancellation).
 * All methods must be called on the main thread.
 */
class ClassicVoice(private val ctx: Context, private val notice: (String) -> Unit) {
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null
    private var token = 0
    private var pendingSpeech: Pair<String, () -> Unit>? = null

    init {
        tts = TextToSpeech(ctx.applicationContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (!ttsReady) notice("Text-to-speech isn't available on this phone. Install \"Speech Services by Google\" from Play Store.")
            pendingSpeech?.let { (t, d) -> pendingSpeech = null; speak(t, d) }
        }
    }

    private fun localeFor(text: String): Locale {
        val pref = Prefs.language
        if (pref.isNotBlank()) return Locale.forLanguageTag(pref)
        if (text.any { it in 'ঀ'..'৿' }) return Locale.forLanguageTag("bn-BD")
        return Locale.getDefault()
    }

    fun speak(text: String, finished: () -> Unit) {
        val t = tts
        if (t == null || !ttsReady) { pendingSpeech = Pair(text, finished); return }
        val loc = localeFor(text)
        val avail = t.isLanguageAvailable(loc)
        if (avail < TextToSpeech.LANG_AVAILABLE) {
            notice("No ${loc.displayLanguage} voice is installed for text-to-speech (Android Settings > Language & input > Text-to-speech). Using the default voice.")
            t.language = Locale.getDefault()
        } else t.language = loc
        t.setSpeechRate(Prefs.speechRate)
        t.setPitch(Prefs.speechPitch)
        val my = ++token
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { if (id == "j$my-last" && my == token) android.os.Handler(ctx.mainLooper).post { finished() } }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { if (my == token) android.os.Handler(ctx.mainLooper).post { finished() } }
        })
        val chunks = text.chunked(3500)
        chunks.forEachIndexed { i, c ->
            t.speak(c, TextToSpeech.QUEUE_ADD, null, if (i == chunks.size - 1) "j$my-last" else "j$my-$i")
        }
    }

    fun stopSpeaking() { token++; tts?.stop() }
    val isSpeaking get() = tts?.isSpeaking == true

    /** One utterance. [result] gets the text, or null when nothing was said. [error] gets a message for real failures. */
    fun listen(result: (String?) -> Unit, error: (String) -> Unit) {
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
            error("This phone has no speech recognition service. Install or enable \"Speech Services by Google\" (or use Live voice with a Gemini key, or type).")
            return
        }
        stopListening()
        val r = SpeechRecognizer.createSpeechRecognizer(ctx)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(b: Bundle?) {
                val t = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                stopListening(); result(t?.takeIf { it.isNotBlank() })
            }
            override fun onError(code: Int) {
                stopListening()
                when (code) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> result(null)
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> error("Microphone permission is off for Jarvis.")
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER ->
                        error("Speech recognition needs an internet connection (or an offline language pack).")
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> error("Speech recognition is busy. Try again in a moment.")
                    else -> error("Speech recognition error $code.")
                }
            }
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(b: Bundle?) {}
            override fun onEvent(t: Int, b: Bundle?) {}
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
        if (Prefs.language.isNotBlank()) i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, Prefs.language)
        r.startListening(i)
    }

    fun stopListening() {
        recognizer?.let { try { it.cancel(); it.destroy() } catch (e: Exception) {} }
        recognizer = null
    }

    fun shutdown() {
        stopListening(); token++
        tts?.stop(); tts?.shutdown(); tts = null
    }
}
