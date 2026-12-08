package com.portal.assistant.wake

import com.portal.commons.audio.CaptureLoss
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for [ForegroundWake] while the Portal sleeps (screen off or a dream showing): the sleeping stack stops the
 * PiP anchor and the main screen but keeps the anchor pinned and the mic unsilenced, so a stop then is no loss and
 * nothing is asked for; waking settles it. Shares [ForegroundWakeFixture] with [ForegroundWakeTest].
 */
class ForegroundWakeAsleepTest : ForegroundWakeFixture() {

    @Test fun theAnchorStoppingWhileThePortalSleepsKeepsListeningWithoutALossOrAnAsk() {
        model.installed = true
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)

        wake.sleepChanged(asleep = true) // the stop comes after: the service checks the screen before forwarding it
        wake.anchorVisibilityChanged(visible = false) // pinned still, but the sleeping stack stops it

        assertEquals(0, detector.pauses) // the Portal keeps an unsilenced mic for a UID foreground at sleep
        assertTrue(handsFree.isEmpty())
        assertEquals(0, pins) // an ask while asleep is refused, and tears down the still-pinned anchor
        assertTrue(later.delays.isEmpty())
    }

    @Test fun theAnchorStartingAgainAtWakeLeavesTheBackoffAsItWas() {
        model.installed = true
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)
        wake.sleepChanged(asleep = true)
        wake.anchorVisibilityChanged(visible = false)

        wake.sleepChanged(asleep = false)
        wake.anchorVisibilityChanged(visible = true) // the stack wakes and starts it by itself
        later.runAll()
        assertTrue(handsFree.isEmpty())
        assertEquals(0, pins)
        assertEquals(1, detector.starts) // never stopped listening

        wake.anchorVisibilityChanged(visible = false) // a dismiss after wake: the first loss, not a second
        assertEquals(5_000L, later.delays.last())
    }

    @Test fun theAnchorStartingBeforeThePortalReportsItselfAwakeIsBackToo() {
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)
        wake.sleepChanged(asleep = true)
        wake.anchorVisibilityChanged(visible = false)

        wake.anchorVisibilityChanged(visible = true) // the dream stops a moment after the screen comes on
        wake.sleepChanged(asleep = false)
        later.runAll()

        assertTrue(handsFree.isEmpty())
        assertEquals(0, pins)
    }

    @Test fun anAnchorThatDoesNotStartWithinTheAnswerWaitAfterWakeIsALoss() {
        model.installed = true
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)
        wake.sleepChanged(asleep = true)
        wake.anchorVisibilityChanged(visible = false)

        wake.sleepChanged(asleep = false)
        assertEquals(listOf(10_000L), later.delays)
        assertEquals(0, detector.pauses) // still held while it may yet start

        later.runAll()
        assertEquals(1, detector.pauses)
        assertEquals(listOf(HandsFreeStatus.Deaf(DeafReason.ANCHOR_LOST)), handsFree)
        assertEquals(5_000L, later.delays.last())
        later.runAll()
        assertEquals(1, pins)
    }

    @Test fun sleepingAgainBeforeTheWakeCheckKeepsHoldingOn() {
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)
        wake.sleepChanged(asleep = true)
        wake.anchorVisibilityChanged(visible = false)
        wake.sleepChanged(asleep = false)

        wake.sleepChanged(asleep = true) // dozed off again within the answer wait
        later.runAll()

        assertTrue(handsFree.isEmpty())
        assertEquals(0, pins)
    }

    @Test fun theMainScreenInFrontAtSleepKeepsListeningUntilItResumesAtWake() {
        model.installed = true
        val wake = foregroundWake()
        wake.foregrounded()

        wake.sleepChanged(asleep = true)
        wake.backgrounded() // paused by the sleep
        assertEquals(0, detector.pauses)
        assertEquals(0, pins)

        wake.sleepChanged(asleep = false)
        wake.foregrounded()
        later.runAll()
        assertTrue(handsFree.isEmpty())
        assertEquals(0, pins)
        assertEquals(0, detector.pauses)
    }

    @Test fun anAnchorLostBeforeSleepIsStillALossAndIsAskedForAtWake() {
        model.installed = true
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)
        wake.anchorVisibilityChanged(visible = false) // dismissed while awake: deaf, re-pin due in 5 s

        wake.sleepChanged(asleep = true)
        later.runAll() // the re-pin falls due while asleep: no ask
        assertEquals(0, pins)
        assertEquals(1, detector.pauses)
        assertEquals(listOf(HandsFreeStatus.Deaf(DeafReason.ANCHOR_LOST)), handsFree)

        wake.sleepChanged(asleep = false)
        assertEquals(1, pins) // at once: a sleep isn't the user dismissing it again
    }

    @Test fun nothingAsksForTheAnchorWhileThePortalSleeps() {
        val wake = foregroundWake()
        wake.sleepChanged(asleep = true)

        wake.standby()
        wake.foregrounded()
        wake.backgrounded()
        wake.handsFreeChanged(enabled = false)
        wake.handsFreeChanged(enabled = true)
        assertEquals(0, pins)

        wake.sleepChanged(asleep = false)
        assertEquals(1, pins)
    }

    @Test fun anAskUnansweredWhileThePortalSleepsLapsesWithoutALoss() {
        val wake = foregroundWake()
        wake.standby()
        wake.sleepChanged(asleep = true)

        later.runAll()
        assertTrue(handsFree.isEmpty())
        assertEquals(listOf(10_000L), later.delays) // no re-pin scheduled

        wake.sleepChanged(asleep = false)
        assertEquals(2, pins)
    }

    @Test fun aSilencedMicWhileThePortalSleepsIsStillDeaf() {
        model.installed = true
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)
        wake.sleepChanged(asleep = true)
        wake.anchorVisibilityChanged(visible = false)

        repeat(2) {
            detector.loses(CaptureLoss.Silenced("digital silence for 2000ms")) // e.g. a call came in
            main.runAll()
            later.runAll()
        }

        assertEquals(listOf(HandsFreeStatus.Deaf(DeafReason.MIC_SILENCED)), handsFree)
    }

    @Test fun aConversationWhileThePortalSleepsReArmsAtItsEnd() {
        model.installed = true
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)
        wake.sleepChanged(asleep = true)
        wake.anchorVisibilityChanged(visible = false)

        wake.conversationStarting()
        wake.conversationEnded()

        assertEquals(2, detector.starts)
    }
}
