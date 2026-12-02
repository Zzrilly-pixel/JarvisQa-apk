package com.erictech.jarvis.android.core

import android.content.Context
import com.erictech.jarvis.android.control.PhoneTools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The turn-by-turn ("Classic") agent: one provider call, tools run on the phone, results fed back, until the model
 * answers in words. Works with Gemini, Claude, OpenAI or a local OpenAI-style server. Like the desktop sidecar's
 * agent loop it stops a model that keeps repeating the same failing call (loopguard.mjs).
 */
class ClassicAgent(private val ctx: Context) {
    private val history = ArrayList<Turn>()

    companion object {
        const val MAX_STEPS = 12
        const val MAX_TURNS = 40
    }

    fun reset() = history.clear()

    /** [frame]: the latest screen picture (JPEG) when the user is sharing their screen. Never throws. */
    suspend fun ask(text: String, frame: ByteArray?, onStep: (String) -> Unit): String {
        val provider = Prefs.provider
        val (chat, err) = ProviderFactory.create(provider)
        if (chat == null) return err ?: "No AI provider is set up."
        for (i in history.indices) {
            val t = history[i]
            if (t is Turn.User && t.imageJpeg != null) history[i] = Turn.User(t.text)
        }
        history.add(Turn.User(text, frame))
        trim()
        val system = Prompt.system(frame != null, live = false)
        val seen = HashMap<String, Int>()
        try {
            for (step in 1..MAX_STEPS) {
                val reply = withContext(Dispatchers.IO) { chat.complete(system, history, PhoneTools.declarations) }
                history.add(Turn.Assistant(reply.text, reply.calls, reply.raw))
                if (reply.calls.isEmpty()) return reply.text.ifBlank { "Done." }
                for (c in reply.calls) {
                    val sig = c.name + c.args.toString()
                    val n = (seen[sig] ?: 0) + 1
                    seen[sig] = n
                    val result = if (n > 3) "Stopped: you've made this exact call ${n - 1} times. Try something different or tell the user what's blocking you."
                    else {
                        onStep(c.name)
                        try { PhoneTools.run(ctx, c.name, c.args) } catch (e: Exception) { "Tool error: ${e.message}" }
                    }
                    history.add(Turn.ToolResult(c.id, c.name, result))
                }
            }
            return "I stopped after $MAX_STEPS steps without finishing. Tell me what to do next."
        } catch (e: ProviderError) {
            // a failed call leaves a dangling user/tool turn: drop back to the last complete exchange
            while (history.isNotEmpty() && history.last() !is Turn.Assistant) history.removeAt(history.size - 1)
            return "I couldn't reach ${provider.label}: ${e.message}"
        }
    }

    private fun trim() {
        while (history.size > MAX_TURNS) history.removeAt(0)
        while (history.isNotEmpty() && history.first() !is Turn.User) history.removeAt(0)
    }
}
