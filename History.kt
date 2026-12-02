package com.erictech.jarvis.android.core

import org.json.JSONObject

/** Conversation history: one JSON line per finished turn, kept in the app's private storage. */
object History {
    data class Entry(val time: Long, val who: String, val text: String)

    @Synchronized
    fun append(who: String, text: String) {
        if (text.isBlank()) return
        val line = JSONObject().put("t", System.currentTimeMillis()).put("who", who).put("text", text).toString()
        Prefs.historyFile().appendText(line + "\n")
    }

    @Synchronized
    fun load(limit: Int = 100): List<Entry> {
        val f = Prefs.historyFile()
        if (!f.exists()) return emptyList()
        return f.readLines().takeLast(limit).mapNotNull {
            try {
                val o = JSONObject(it)
                Entry(o.optLong("t"), o.optString("who"), o.optString("text"))
            } catch (e: Exception) { null }
        }
    }

    @Synchronized
    fun clear() { Prefs.historyFile().delete() }
}
