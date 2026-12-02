package com.erictech.jarvis.android.core

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.File

/** Providers the original Jarvis offered (Gemini, Claude, ChatGPT/OpenAI, local models through an OpenAI-style server). */
enum class Provider(val id: String, val label: String, val defaultModel: String, val keyLink: String) {
    GEMINI("gemini", "Google Gemini", "gemini-2.5-flash", "https://aistudio.google.com/apikey"),
    ANTHROPIC("anthropic", "Anthropic Claude", "claude-sonnet-4-5", "https://platform.claude.com/settings/keys"),
    OPENAI("openai", "OpenAI", "gpt-4o-mini", "https://platform.openai.com/api-keys"),
    LOCAL("local", "Local (Ollama / LM Studio)", "llama3.2-vision", "");

    companion object {
        fun of(id: String?): Provider = values().firstOrNull { it.id == id } ?: GEMINI
    }
}

/**
 * Settings and API keys. Keys live only in EncryptedSharedPreferences (AES-256, key held by the Android Keystore):
 * never in the APK, never in logs, never in plain preferences. If secure storage is unavailable we say so
 * instead of falling back to plaintext.
 */
object Prefs {
    private lateinit var app: Context
    private lateinit var plain: SharedPreferences
    private var secret: SharedPreferences? = null
    var secretError: String? = null
        private set

    fun init(ctx: Context) {
        app = ctx.applicationContext
        plain = app.getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)
        try {
            val key = MasterKey.Builder(app).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            secret = EncryptedSharedPreferences.create(
                app, "jarvis_secrets", key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        } catch (e: Exception) {
            secret = null
            secretError = "Secure key storage is not available on this phone (${e.javaClass.simpleName}). Keys cannot be saved."
        }
    }

    // ---- keys ----
    fun apiKey(p: Provider): String = secret?.getString("key_${p.id}", "") ?: ""
    fun setApiKey(p: Provider, key: String): Boolean {
        val s = secret ?: return false
        s.edit().putString("key_${p.id}", key.trim()).apply()
        return true
    }
    fun hasKey(p: Provider) = p == Provider.LOCAL || apiKey(p).isNotBlank()

    // ---- settings ----
    var provider: Provider
        get() = Provider.of(plain.getString("provider", Provider.GEMINI.id))
        set(v) = plain.edit().putString("provider", v.id).apply()

    fun model(p: Provider): String = plain.getString("model_${p.id}", null)?.takeIf { it.isNotBlank() } ?: p.defaultModel
    fun setModel(p: Provider, m: String) = plain.edit().putString("model_${p.id}", m.trim()).apply()

    /** Base URL for the "Local" provider, e.g. http://192.168.0.10:11434/v1 (Ollama) or :1234/v1 (LM Studio). */
    var localBaseUrl: String
        get() = plain.getString("local_url", "http://192.168.0.10:11434/v1") ?: ""
        set(v) = plain.edit().putString("local_url", v.trim()).apply()

    /** Gemini Live model. Default is the name the original Jarvis uses (voicemode.mjs); editable if Google renames it. */
    var liveModel: String
        get() = plain.getString("live_model", "gemini-3.8-live")?.takeIf { it.isNotBlank() } ?: "gemini-3.8-live"
        set(v) = plain.edit().putString("live_model", v.trim()).apply()
    var liveVoice: String
        get() = plain.getString("live_voice", "Charon") ?: "Charon"
        set(v) = plain.edit().putString("live_voice", v.trim()).apply()

    /** "en-US", "bn-BD" or "" (follow the phone). Used by speech recognition and text-to-speech. */
    var language: String
        get() = plain.getString("language", "") ?: ""
        set(v) = plain.edit().putString("language", v).apply()
    var speechRate: Float
        get() = plain.getFloat("rate", 1.0f)
        set(v) = plain.edit().putFloat("rate", v).apply()
    var speechPitch: Float
        get() = plain.getFloat("pitch", 1.0f)
        set(v) = plain.edit().putFloat("pitch", v).apply()
    /** Keep listening after each spoken reply in classic mode. */
    var conversationMode: Boolean
        get() = plain.getBoolean("conv", true)
        set(v) = plain.edit().putBoolean("conv", v).apply()

    // ---- safety (defaults match the original README: risky things start off) ----
    var allowActions: Boolean
        get() = plain.getBoolean("allowActions", false)
        set(v) = plain.edit().putBoolean("allowActions", v).apply()
    var skipAllow: Boolean
        get() = plain.getBoolean("skipAllow", false)
        set(v) = plain.edit().putBoolean("skipAllow", v).apply()
    fun policy() = Safety.Policy(allowActions, skipAllow)

    // ---- screen sharing cost controls ----
    var frameIntervalMs: Long
        get() = plain.getLong("frameMs", 2000L)
        set(v) = plain.edit().putLong("frameMs", v).apply()
    var frameMaxDim: Int
        get() = plain.getInt("frameDim", 640)
        set(v) = plain.edit().putInt("frameDim", v).apply()
    var jpegQuality: Int
        get() = plain.getInt("jpegQ", 50)
        set(v) = plain.edit().putInt("jpegQ", v).apply()

    fun historyFile(): File = File(app.filesDir, "history.jsonl")
}
