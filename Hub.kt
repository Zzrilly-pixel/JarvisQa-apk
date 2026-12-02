package com.erictech.jarvis.android.core

import android.os.Handler
import android.os.Looper

/** Where the service reports to the screen. Always delivered on the main thread. */
object Hub {
    interface Listener {
        fun onStatus(voice: String, screen: String, detail: String)
        fun onCaption(who: String, text: String, done: Boolean)
        fun onNotice(text: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<Listener>()

    @Volatile var voice = "off"    // off | listening | thinking | speaking | live-connecting | live
    @Volatile var screen = "off"   // off | active | paused
    @Volatile var detail = ""

    fun add(l: Listener) { listeners.add(l); l.onStatus(voice, screen, detail) }
    fun remove(l: Listener) { listeners.remove(l) }

    fun status(voice: String = this.voice, screen: String = this.screen, detail: String = "") {
        this.voice = voice; this.screen = screen; this.detail = detail
        main.post { listeners.toList().forEach { it.onStatus(voice, screen, detail) } }
    }
    fun caption(who: String, text: String, done: Boolean) {
        if (done) History.append(who, text)
        main.post { listeners.toList().forEach { it.onCaption(who, text, done) } }
    }
    fun notice(text: String) { main.post { listeners.toList().forEach { it.onNotice(text) } } }
}
