package com.erictech.jarvis.android

import com.erictech.jarvis.android.live.LiveEvent
import com.erictech.jarvis.android.live.LiveParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class LiveParserTest {
    private val dec: (String) -> ByteArray = { Base64.getDecoder().decode(it) }
    private fun parse(s: String) = LiveParser.parse(s, dec)

    @Test fun setupComplete() {
        assertTrue(parse("""{"setupComplete":{}}""").single() is LiveEvent.SetupComplete)
    }

    @Test fun audioChunkUsesTheRateInTheMimeType() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val b64 = Base64.getEncoder().encodeToString(pcm)
        val e = parse("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$b64"}}]}}}""").single() as LiveEvent.Audio
        assertEquals(24000, e.rate)
        assertEquals(pcm.toList(), e.pcm.toList())
    }

    @Test fun captionsInterruptAndTurnComplete() {
        val ev = parse("""{"serverContent":{"inputTranscription":{"text":"hello"},"outputTranscription":{"text":"hi"},"interrupted":true,"turnComplete":true}}""")
        assertEquals(listOf("Interrupted", "InputText", "OutputText", "TurnComplete"), ev.map { it.javaClass.simpleName })
        assertEquals("hello", (ev[1] as LiveEvent.InputText).text)
        assertEquals("hi", (ev[2] as LiveEvent.OutputText).text)
    }

    @Test fun toolCallAndCancel() {
        val ev = parse("""{"toolCall":{"functionCalls":[{"id":"c1","name":"tap","args":{"text":"Search"}}]},"toolCallCancellation":{"ids":["c0"]}}""")
        val calls = (ev[0] as LiveEvent.ToolCalls).calls
        assertEquals("c1", calls[0].id)
        assertEquals("tap", calls[0].name)
        assertEquals("Search", calls[0].args.getString("text"))
        assertEquals(listOf("c0"), (ev[1] as LiveEvent.ToolCancel).ids)
    }

    @Test fun resumptionHandleOnlyWhenResumable() {
        assertEquals("h1", (parse("""{"sessionResumptionUpdate":{"newHandle":"h1","resumable":true}}""").single() as LiveEvent.Resume).handle)
        assertTrue(parse("""{"sessionResumptionUpdate":{"newHandle":"h1","resumable":false}}""").isEmpty())
    }

    @Test fun goAwayAndGarbage() {
        assertTrue(parse("""{"goAway":{"timeLeft":"5s"}}""").single() is LiveEvent.GoAway)
        assertTrue(parse("not json").isEmpty())
    }

    @Test fun failureReasonsMatchTheDesktopApp() {
        assertEquals("key", LiveParser.reasonFor("API key not valid"))
        assertEquals("key", LiveParser.reasonFor("permission denied"))
        assertEquals("quota", LiveParser.reasonFor("Resource exhausted"))
        assertEquals("quota", LiveParser.reasonFor("rate limit"))
        assertNull(LiveParser.reasonFor("connection reset"))
    }
}
