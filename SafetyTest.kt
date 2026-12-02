package com.erictech.jarvis.android

import com.erictech.jarvis.android.core.Safety
import com.erictech.jarvis.android.core.Safety.Level
import com.erictech.jarvis.android.core.Safety.Policy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyTest {
    private val on = Policy(allowActions = true)

    @Test fun riskyLabelsAskFirst() {
        for (l in listOf("Delete", "Delete post", "Pay now", "Send", "Sign out", "Uninstall", "Place order", "Buy", "Checkout", "Cancel subscription")) {
            assertTrue("$l should be risky", Safety.isRiskyLabel(l))
            assertEquals(Level.ASK, Safety.checkTap(l, "com.android.chrome", on).level)
        }
    }

    @Test fun harmlessLabelsAreSafe() {
        for (l in listOf("Search", "Next", "Open", "Compose", "Notes", "Settings", "Play", "Android tutorials", "Sender name")) {
            assertFalse("$l should be safe", Safety.isRiskyLabel(l))
            assertEquals(Level.SAFE, Safety.checkTap(l, "com.android.chrome", on).level)
        }
    }

    @Test fun wordBoundariesLikeTheOriginal() {
        assertFalse(Safety.isRiskyLabel("Payment history is empty".replace("Payment", "Pigment")))
        assertFalse(Safety.isRiskyLabel("Spay clinic"))
        assertTrue(Safety.isRiskyLabel("Pay"))
    }

    @Test fun otherLanguagesAndBengali() {
        assertTrue(Safety.isRiskyLabel("Eliminar"))
        assertTrue(Safety.isRiskyLabel("删除"))
        assertTrue(Safety.isRiskyLabel("পেমেন্ট করুন"))
        assertTrue(Safety.isRiskyLabel("ডিলিট"))
        assertFalse(Safety.isRiskyLabel("খুলুন"))
    }

    @Test fun riskyKindNamesTheKind() {
        assertEquals("delete", Safety.riskyKind("Delete post"))
        assertEquals("sign out", Safety.riskyKind("Sign out"))
    }

    @Test fun skipAllowSkipsRiskyLabelsButNotAppRules() {
        val skip = Policy(allowActions = true, skipAllow = true)
        assertEquals(Level.SAFE, Safety.checkTap("Delete", "com.android.chrome", skip).level)
        assertEquals(Level.ASK, Safety.checkTap("Next", "com.bKash.customerapp", skip).level)
        assertEquals(Level.BLOCK, Safety.checkTap("Next", "com.termux", skip).level)
    }

    @Test fun everythingIsOffUntilActionsAreAllowed() {
        val off = Policy()
        assertEquals(Level.BLOCK, Safety.checkTap("Next", "com.android.chrome", off).level)
        assertEquals(Level.BLOCK, Safety.checkTapAt("com.android.chrome", off).level)
        assertEquals(Level.BLOCK, Safety.checkType("com.android.chrome", false, off).level)
        assertEquals(Level.BLOCK, Safety.checkNavigate("com.android.chrome", off).level)
        assertEquals(Level.BLOCK, Safety.checkUrl("https://example.com", off).level)
    }

    @Test fun neverTypesPasswordsOrDrivesItself() {
        assertEquals(Level.BLOCK, Safety.checkType("com.android.chrome", true, on).level)
        assertEquals(Level.BLOCK, Safety.checkTap("OK", Safety.OWN_PACKAGE, on).level)
        assertEquals(Level.BLOCK, Safety.checkType("com.bitwarden.mobile", false, on).level)
        assertEquals(Level.SAFE, Safety.checkType("com.google.android.keep", false, on).level)
    }

    @Test fun financialAppsAskForTypingToo() {
        assertEquals(Level.ASK, Safety.checkType("com.konasl.nagad", false, on).level)
        assertEquals(Level.ASK, Safety.checkTapAt("com.bKash.customerapp", on).level)
    }

    @Test fun onlyWebLinksOpen() {
        assertEquals(Level.SAFE, Safety.checkUrl("https://youtube.com", on).level)
        assertEquals(Level.SAFE, Safety.checkUrl("  HTTP://example.com", on).level)
        for (u in listOf("file:///sdcard/x", "intent://x#Intent;end", "javascript:alert(1)", "content://sms/inbox", "tel:123")) {
            assertEquals(u, Level.BLOCK, Safety.checkUrl(u, on).level)
        }
    }

    @Test fun typedTextIsRedactedInLogs() {
        val r = Safety.redactArgs("type_text", mapOf("text" to "my secret", "replace" to true))
        assertEquals("[9 chars]", r["text"])
        assertEquals(true, r["replace"])
    }
}
