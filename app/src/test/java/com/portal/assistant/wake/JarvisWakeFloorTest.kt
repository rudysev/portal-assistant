package com.portal.assistant.wake

import com.portal.commons.audio.WakeMatcher
import com.portal.commons.audio.WakeMatcher.RecWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The "hey jarvis" keyword floor of Jarvis's own detector: [VoskDetector.JARVIS_MIN_CONF]. */
class JarvisWakeFloorTest {

    private fun rec(vararg w: Pair<String, Double>) = w.map { (word, conf) -> RecWord(word, conf) }

    private fun match(vararg w: Pair<String, Double>) = WakeMatcher.match(rec(*w), listOf(VoskDetector.WAKE_WORD))

    @Test fun theSpeakerphoneFalseWakeIsRejected() {
        // Observed live: French from a FaceTime call on speaker across the room decoded a clean "hey jarvis" with
        // jarvis at 0.90, clearing every other gate. Genuine wakes on the Portal decode jarvis at 0.98 or above.
        assertNull(match("hey" to 0.94, "jarvis" to 0.90))
    }

    @Test fun aWakeAtTheFloorStillFires() {
        assertEquals("jarvis", match("hey" to 1.0, "jarvis" to 0.95))
    }
}
