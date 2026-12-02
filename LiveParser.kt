package com.erictech.jarvis.android.live

import android.util.Base64
import com.erictech.jarvis.android.core.ToolCall
import org.json.JSONObject

/** What one Gemini Live server message says. Pure parsing, so it is unit-tested without a network (LiveParserTest). */
sealed class LiveEvent {
    object SetupComplete : LiveEvent()
    class Audio(val pcm: ByteArray, val rate: Int) : LiveEvent()
    class InputText(val text: String) : LiveEvent()
    class OutputText(val text: String) : LiveEvent()
    class ModelOutput : LiveEvent() // the model produced something that isn't its voice yet
    object Interrupted : LiveEvent()
    object TurnComplete : LiveEvent()
    class ToolCalls(val calls: List<ToolCall>) : LiveEvent()
    class ToolCancel(val ids: List<String>) : LiveEvent()
    class Resume(val handle: String) : LiveEvent()
    object GoAway : LiveEvent()
}

object LiveParser {
    const val DEFAULT_RATE = 24000

    fun parse(json: String, decode: (String) -> ByteArray = { Base64.decode(it, Base64.DEFAULT) }): List<LiveEvent> {
        val out = ArrayList<LiveEvent>()
        val m = try { JSONObject(json) } catch (e: Exception) { return out }
        if (m.has("setupComplete")) out.add(LiveEvent.SetupComplete)
        m.optJSONObject("sessionResumptionUpdate")?.let {
            val h = it.optString("newHandle")
            if (it.optBoolean("resumable") && h.isNotEmpty()) out.add(LiveEvent.Resume(h))
        }
        if (m.has("goAway")) { out.add(LiveEvent.GoAway); return out }
        m.optJSONObject("toolCall")?.let { tc ->
            val arr = tc.optJSONArray("functionCalls")
            val calls = ArrayList<ToolCall>()
            if (arr != null) for (i in 0 until arr.length()) {
                val f = arr.getJSONObject(i)
                calls.add(ToolCall(f.optString("id", "live-call-$i"), f.optString("name"), f.optJSONObject("args") ?: JSONObject()))
            }
            out.add(LiveEvent.ToolCalls(calls))
        }
        m.optJSONObject("toolCallCancellation")?.let { c ->
            val ids = ArrayList<String>()
            c.optJSONArray("ids")?.let { for (i in 0 until it.length()) ids.add(it.getString(i)) }
            out.add(LiveEvent.ToolCancel(ids))
        }
        val c = m.optJSONObject("serverContent") ?: return out
        if (c.optBoolean("interrupted")) out.add(LiveEvent.Interrupted)
        c.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { out.add(LiveEvent.InputText(it)) }
        val parts = c.optJSONObject("modelTurn")?.optJSONArray("parts")
        if (parts != null) for (i in 0 until parts.length()) {
            val d = parts.getJSONObject(i).optJSONObject("inlineData")
            val data = d?.optString("data").orEmpty()
            val mime = d?.optString("mimeType").orEmpty()
            if (data.isNotEmpty() && mime.startsWith("audio/")) {
                val rate = Regex("rate=(\\d+)").find(mime)?.groupValues?.get(1)?.toIntOrNull() ?: DEFAULT_RATE
                out.add(LiveEvent.Audio(decode(data), rate))
            } else if (d == null) {
                out.add(LiveEvent.ModelOutput())
            }
        }
        c.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let { out.add(LiveEvent.OutputText(it)) }
        if (c.optBoolean("turnComplete")) out.add(LiveEvent.TurnComplete)
        return out
    }

    /** Same sorting of failures as reasonFor() in live.mjs. */
    fun reasonFor(text: String?): String? {
        val s = text ?: ""
        if (Regex("api[ _-]?key|permission[ _-]?denied|unauthori[sz]ed|\\b40[13]\\b", RegexOption.IGNORE_CASE).containsMatchIn(s)) return "key"
        if (Regex("quota|resource[ _-]?exhausted|rate[ -]?limit|\\b429\\b", RegexOption.IGNORE_CASE).containsMatchIn(s)) return "quota"
        return null
    }
}
