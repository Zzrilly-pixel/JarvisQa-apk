package com.erictech.jarvis.android.core

import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** One tool the model may call. [params] is a JSON-schema object. */
data class ToolDecl(val name: String, val description: String, val params: JSONObject)
data class ToolCall(val id: String, val name: String, val args: JSONObject)

sealed class Turn {
    class User(val text: String, val imageJpeg: ByteArray? = null) : Turn()
    /** [raw] keeps a provider's own message parts (Gemini thought signatures must be sent back unchanged). */
    class Assistant(val text: String, val calls: List<ToolCall>, val raw: Any? = null) : Turn()
    class ToolResult(val callId: String, val name: String, val result: String) : Turn()
}

class Reply(val text: String, val calls: List<ToolCall>, val raw: Any? = null)

/** kind: key | quota | network | blocked | other. Messages never contain the API key. */
class ProviderError(val kind: String, message: String) : Exception(message)

interface ChatProvider {
    /** Blocking: call from a background thread. Only the newest user image in [history] is sent. */
    fun complete(system: String, history: List<Turn>, tools: List<ToolDecl>): Reply
}

internal object Http {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val JSON = "application/json; charset=utf-8".toMediaType()

    fun post(url: String, headers: Map<String, String>, body: JSONObject): JSONObject {
        val b = Request.Builder().url(url).post(body.toString().toRequestBody(JSON))
        headers.forEach { (k, v) -> b.header(k, v) }
        try {
            client.newCall(b.build()).execute().use { r ->
                val text = r.body?.string() ?: ""
                if (!r.isSuccessful) throw error(r.code, text)
                return JSONObject(text)
            }
        } catch (e: ProviderError) {
            throw e
        } catch (e: IOException) {
            throw ProviderError("network", "Network problem: ${e.message ?: e.javaClass.simpleName}")
        } catch (e: org.json.JSONException) {
            throw ProviderError("other", "The provider sent something I couldn't read.")
        }
    }

    private fun error(code: Int, body: String): ProviderError {
        val msg = try {
            val o = JSONObject(body)
            val e = o.opt("error")
            when (e) { is JSONObject -> e.optString("message"); is String -> e; else -> "" }
        } catch (ex: Exception) { "" }.take(300)
        return when (code) {
            401, 403 -> ProviderError("key", "The provider rejected the API key ($code). Check it in Settings.")
            400 -> if (msg.contains("API key", true)) ProviderError("key", "The API key looks invalid.") else ProviderError("other", "Request error: $msg")
            429 -> ProviderError("quota", "Rate limit or quota reached (429). Free allowances run out; try again later or check your plan.")
            else -> ProviderError("other", "Provider error $code: $msg")
        }
    }
}

private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)

/** Only the last user turn that carries a picture keeps it: older frames would cost tokens for nothing. */
private fun lastImageIndex(h: List<Turn>): Int = h.indexOfLast { it is Turn.User && it.imageJpeg != null }

// ---------------------------------------------------------------- Gemini
class GeminiChat(private val key: String, private val model: String) : ChatProvider {
    override fun complete(system: String, history: List<Turn>, tools: List<ToolDecl>): Reply {
        val contents = JSONArray()
        val img = lastImageIndex(history)
        var i = 0
        while (i < history.size) {
            val t = history[i]
            when (t) {
                is Turn.User -> {
                    val parts = JSONArray().put(JSONObject().put("text", t.text))
                    if (i == img && t.imageJpeg != null) {
                        parts.put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", b64(t.imageJpeg))))
                    }
                    contents.put(JSONObject().put("role", "user").put("parts", parts))
                }
                is Turn.Assistant -> {
                    val raw = t.raw
                    val parts = if (raw is JSONArray) raw else JSONArray().apply {
                        if (t.text.isNotBlank()) put(JSONObject().put("text", t.text))
                        t.calls.forEach { put(JSONObject().put("functionCall", JSONObject().put("name", it.name).put("args", it.args))) }
                    }
                    contents.put(JSONObject().put("role", "model").put("parts", parts))
                }
                is Turn.ToolResult -> {
                    val parts = JSONArray()
                    while (i < history.size && history[i] is Turn.ToolResult) {
                        val r = history[i] as Turn.ToolResult
                        parts.put(JSONObject().put("functionResponse", JSONObject().put("name", r.name).put("response", JSONObject().put("result", r.result))))
                        i++
                    }
                    i--
                    contents.put(JSONObject().put("role", "user").put("parts", parts))
                }
            }
            i++
        }
        val body = JSONObject().put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system)))).put("contents", contents)
        if (tools.isNotEmpty()) {
            val decls = JSONArray()
            tools.forEach { decls.put(JSONObject().put("name", it.name).put("description", it.description).put("parameters", it.params)) }
            body.put("tools", JSONArray().put(JSONObject().put("functionDeclarations", decls)))
        }
        val res = Http.post("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent", mapOf("x-goog-api-key" to key), body)
        val block = res.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
        if (block.isNotEmpty()) throw ProviderError("blocked", "Gemini blocked the request ($block).")
        val parts = res.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
        val text = StringBuilder()
        val calls = ArrayList<ToolCall>()
        for (k in 0 until parts.length()) {
            val p = parts.getJSONObject(k)
            if (p.optBoolean("thought", false)) continue
            if (p.has("text")) text.append(p.getString("text"))
            p.optJSONObject("functionCall")?.let { fc ->
                calls.add(ToolCall("call-${System.nanoTime()}-$k", fc.getString("name"), fc.optJSONObject("args") ?: JSONObject()))
            }
        }
        return Reply(text.toString().trim(), calls, parts)
    }
}

// ---------------------------------------------------------------- Claude
class ClaudeChat(private val key: String, private val model: String) : ChatProvider {
    override fun complete(system: String, history: List<Turn>, tools: List<ToolDecl>): Reply {
        val msgs = JSONArray()
        val img = lastImageIndex(history)
        var i = 0
        while (i < history.size) {
            val t = history[i]
            when (t) {
                is Turn.User -> {
                    val c = JSONArray()
                    if (i == img && t.imageJpeg != null) {
                        c.put(JSONObject().put("type", "image").put("source", JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", b64(t.imageJpeg))))
                    }
                    c.put(JSONObject().put("type", "text").put("text", t.text))
                    msgs.put(JSONObject().put("role", "user").put("content", c))
                }
                is Turn.Assistant -> {
                    val c = JSONArray()
                    if (t.text.isNotBlank()) c.put(JSONObject().put("type", "text").put("text", t.text))
                    t.calls.forEach { c.put(JSONObject().put("type", "tool_use").put("id", it.id).put("name", it.name).put("input", it.args)) }
                    msgs.put(JSONObject().put("role", "assistant").put("content", c))
                }
                is Turn.ToolResult -> {
                    val c = JSONArray()
                    while (i < history.size && history[i] is Turn.ToolResult) {
                        val r = history[i] as Turn.ToolResult
                        c.put(JSONObject().put("type", "tool_result").put("tool_use_id", r.callId).put("content", r.result))
                        i++
                    }
                    i--
                    msgs.put(JSONObject().put("role", "user").put("content", c))
                }
            }
            i++
        }
        val body = JSONObject().put("model", model).put("max_tokens", 1024).put("system", system).put("messages", msgs)
        if (tools.isNotEmpty()) {
            val arr = JSONArray()
            tools.forEach { arr.put(JSONObject().put("name", it.name).put("description", it.description).put("input_schema", it.params)) }
            body.put("tools", arr)
        }
        val res = Http.post("https://api.anthropic.com/v1/messages", mapOf("x-api-key" to key, "anthropic-version" to "2023-06-01"), body)
        val content = res.optJSONArray("content") ?: JSONArray()
        val text = StringBuilder()
        val calls = ArrayList<ToolCall>()
        for (k in 0 until content.length()) {
            val b = content.getJSONObject(k)
            when (b.optString("type")) {
                "text" -> text.append(b.optString("text"))
                "tool_use" -> calls.add(ToolCall(b.getString("id"), b.getString("name"), b.optJSONObject("input") ?: JSONObject()))
            }
        }
        return Reply(text.toString().trim(), calls)
    }
}

// ---------------------------------------------------------------- OpenAI (and OpenAI-compatible local servers)
class OpenAIChat(private val key: String, private val model: String, private val baseUrl: String) : ChatProvider {
    override fun complete(system: String, history: List<Turn>, tools: List<ToolDecl>): Reply {
        val msgs = JSONArray().put(JSONObject().put("role", "system").put("content", system))
        val img = lastImageIndex(history)
        history.forEachIndexed { i, t ->
            when (t) {
                is Turn.User -> {
                    if (i == img && t.imageJpeg != null) {
                        val c = JSONArray()
                            .put(JSONObject().put("type", "text").put("text", t.text))
                            .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:image/jpeg;base64," + b64(t.imageJpeg))))
                        msgs.put(JSONObject().put("role", "user").put("content", c))
                    } else {
                        msgs.put(JSONObject().put("role", "user").put("content", t.text))
                    }
                }
                is Turn.Assistant -> {
                    val m = JSONObject().put("role", "assistant").put("content", if (t.text.isBlank()) JSONObject.NULL else t.text)
                    if (t.calls.isNotEmpty()) {
                        val tc = JSONArray()
                        t.calls.forEach {
                            tc.put(JSONObject().put("id", it.id).put("type", "function")
                                .put("function", JSONObject().put("name", it.name).put("arguments", it.args.toString())))
                        }
                        m.put("tool_calls", tc)
                    }
                    msgs.put(m)
                }
                is Turn.ToolResult -> msgs.put(JSONObject().put("role", "tool").put("tool_call_id", t.callId).put("content", t.result))
            }
        }
        val body = JSONObject().put("model", model).put("messages", msgs)
        if (tools.isNotEmpty()) {
            val arr = JSONArray()
            tools.forEach {
                arr.put(JSONObject().put("type", "function").put("function",
                    JSONObject().put("name", it.name).put("description", it.description).put("parameters", it.params)))
            }
            body.put("tools", arr)
        }
        val headers = if (key.isBlank()) emptyMap() else mapOf("Authorization" to "Bearer $key")
        val res = Http.post(baseUrl.trimEnd('/') + "/chat/completions", headers, body)
        val msg = res.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
            ?: throw ProviderError("other", "The provider sent no answer.")
        val calls = ArrayList<ToolCall>()
        val tcs = msg.optJSONArray("tool_calls")
        if (tcs != null) for (k in 0 until tcs.length()) {
            val c = tcs.getJSONObject(k)
            val f = c.getJSONObject("function")
            val args = try { JSONObject(f.optString("arguments", "{}").ifBlank { "{}" }) } catch (e: Exception) { JSONObject() }
            calls.add(ToolCall(c.optString("id", "call-$k"), f.getString("name"), args))
        }
        val content = if (msg.isNull("content")) "" else msg.optString("content", "")
        return Reply(content.trim(), calls)
    }
}

object ProviderFactory {
    /** Never throws; returns the provider or an error string for the user. */
    fun create(p: Provider): Pair<ChatProvider?, String?> {
        val key = Prefs.apiKey(p)
        if (p != Provider.LOCAL && key.isBlank()) return Pair(null, "No ${p.label} API key yet. Add one in Settings.")
        val model = Prefs.model(p)
        return Pair(
            when (p) {
                Provider.GEMINI -> GeminiChat(key, model)
                Provider.ANTHROPIC -> ClaudeChat(key, model)
                Provider.OPENAI -> OpenAIChat(key, model, "https://api.openai.com/v1")
                Provider.LOCAL -> OpenAIChat(key, model, Prefs.localBaseUrl)
            }, null,
        )
    }
}
