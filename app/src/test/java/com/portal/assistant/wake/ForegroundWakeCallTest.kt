package com.portal.assistant.wake

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JVM tests for [ForegroundWake] during a phone or video call: a call always wins the mic. Calls were lost when the
 * one-app work deleted portal-wake's mic arbiter, and Jarvis held the mic through Portal calls (gen1, Dec 2026).
 */
class ForegroundWakeCallTest : ForegroundWakeFixture() {
    @Test fun aCallReleasesTheWakeMicAndItsEndReArms() {
        model.installed = true
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)

        wake.callChanged(inCall = true)
        assertEquals(1, detector.pauses)

        wake.callChanged(inCall = false)
        assertEquals(2, detector.starts)
    }

    @Test fun nothingArmsDuringACall() {
        model.installed = true
        val wake = foregroundWake()
        wake.callChanged(inCall = true)

        wake.anchorVisibilityChanged(visible = true)
        wake.foregrounded()
        wake.conversationEnded()

        assertEquals(0, detectors.size) // never built, so never opened the mic
    }

    @Test fun aCallEndingAwayFromForegroundDoesNotArm() {
        model.installed = true
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)
        wake.callChanged(inCall = true)
        wake.anchorVisibilityChanged(visible = false)

        wake.callChanged(inCall = false)

        assertEquals(1, detector.starts)
    }

    @Test fun aCallIsNotDeafness() {
        model.installed = true
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)
        val before = handsFree.toList()

        wake.callChanged(inCall = true)

        assertEquals(before, handsFree)
    }

    @Test fun repeatedCallReportsChangeNothing() {
        model.installed = true
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)

        wake.callChanged(inCall = true)
        wake.callChanged(inCall = true)
        wake.callChanged(inCall = false)
        wake.callChanged(inCall = false)

        assertEquals(1, detector.pauses)
        assertEquals(2, detector.starts)
    }
}
