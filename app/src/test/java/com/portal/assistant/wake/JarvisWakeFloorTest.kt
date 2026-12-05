package com.portal.assistant.wake

import com.portal.commons.audio.WakeMatcher
import com.portal.commons.audio.WakeMatcher.RecWord
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The "hey jarvis" keyword floor of Jarvis's detector: [WakeMatcher.KEYWORD_MIN_CONF]. */
class JarvisWakeFloorTest {

    private fun match(vararg w: Pair<String, Double>) = WakeMatcher.match(w.map { (word, conf) -> RecWord(word, conf) })

    @Test fun theSpeakerphoneFalseWakeIsRejected() {
        // Observed live: French from a FaceTime call on speaker across the room decoded a clean "hey jarvis" with
        // jarvis at 0.90, clearing every other gate. Genuine wakes on the Portal decode jarvis at 0.98 or above.
        assertFalse(match("hey" to 0.94, "jarvis" to 0.90))
    }

    @Test fun aWakeAtTheFloorStillFires() {
        assertTrue(match("hey" to 1.0, "jarvis" to 0.95))
    }
}
