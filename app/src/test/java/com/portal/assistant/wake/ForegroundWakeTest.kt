package com.portal.assistant.wake

import com.portal.commons.audio.CaptureLoss
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.Executor

/**
 * JVM tests for [ForegroundWake]'s rules — when it arms, pauses, asks for the PiP anchor, downloads, retries and gives
 * up — driven only through its calls and callbacks, with a scripted [FakeWakeModelStore], a recording [FakeDetector],
 * a counted anchor port and hand-stepped `io` and `main` executors (the test picks when the download runs and when its
 * result lands).
 */
class ForegroundWakeTest {

    private val model = FakeWakeModelStore()
    private val io = SteppedExecutor()
    private val main = SteppedExecutor()
    private val later = DelayedExecutor()
    private val detectors = mutableListOf<FakeDetector>()
    private var wakes = 0
    private val setups = mutableListOf<ModelSetup>()
    private val handsFree = mutableListOf<HandsFreeStatus>() // each change of the hands-free status, in order
    private val events = mutableListOf<String>() // detector pauses and wakes, in order
    private var micPermitted = true
    private var online = true
    private var pins = 0 // times foreground wake asked for the PiP anchor
    private var unpins = 0 // times it asked for the anchor to go

    private fun foregroundWake() = ForegroundWake(
        handsFree = true, // the Settings default
        micPermitted = { micPermitted },
        online = { online },
        model = model,
        detectors = { dir, listener -> FakeDetector(dir, listener, events).also { detectors += it } },
        io = io,
        main = main,
        later = later,
        onWake = {
            wakes++
            events += "onWake"
        },
        onSetup = { setups += it },
        onHandsFreeStatus = { handsFree += it },
        pinAnchor = { pins++ },
        unpinAnchor = { unpins++ },
    )

    /** The one detector built so far. */
    private val detector get() = detectors.single()

    @Test fun aGen1ArmsWhileTheMainScreenIsResumed() {
        // No device gate: a gen1 (API 28) arms its own detector exactly like a gen2, nothing hands off to portal-wake.
        model.installed = true
        val wake = foregroundWake()

        wake.foregrounded()

        assertEquals(1, detector.starts)
        assertEquals(0, model.installs)
    }

    @Test fun aGen1ArmsWhileTheAnchorIsVisibleAndTheMainScreenIsNot() {
        model.installed = true
        val wake = foregroundWake()

        wake.anchorVisibilityChanged(visible = true)

        assertEquals(1, detector.starts)
    }

    @Test fun losingTheAnchorPausesWhenTheMainScreenIsNotInFront() {
        model.installed = true
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)

        wake.anchorVisibilityChanged(visible = false)

        assertEquals(1, detector.pauses)
        assertFalse(detector.closed) // the model stays loaded
    }

    @Test fun losingTheAnchorKeepsListeningWhileTheMainScreenIsInFront() {
        model.installed = true
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)
        wake.foregrounded()

        wake.anchorVisibilityChanged(visible = false)
        assertEquals(0, detector.pauses)

        wake.backgrounded() // and leaving the main screen with no anchor does pause
        assertEquals(1, detector.pauses)
    }

    @Test fun leavingTheMainScreenKeepsListeningWhileTheAnchorIsVisible() {
        model.installed = true
        val wake = foregroundWake()
        wake.foregrounded()
        wake.anchorVisibilityChanged(visible = true) // already listening: not restarted

        wake.backgrounded()

        assertEquals(0, detector.pauses)
        assertEquals(1, detector.starts)
    }

    @Test fun standbyAsksForTheAnchorWhenItIsNotVisible() {
        val wake = foregroundWake()

        wake.standby()

        assertEquals(1, pins)
    }

    @Test fun standbyDoesNotAskForTheAnchorWhileItIsVisible() {
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)

        wake.standby()

        assertEquals(0, pins)
    }

    @Test fun standbyAfterCloseAsksForNothing() {
        val wake = foregroundWake()
        wake.close()

        wake.standby()

        assertEquals(0, pins)
    }

    @Test fun losingTheAnchorAsksForItAgainAfterTheDelay() {
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)

        wake.anchorVisibilityChanged(visible = false) // dismissed, or another app's PiP took its place
        assertEquals(0, pins) // not instantly: that would fight the user's dismiss
        assertEquals(listOf(5_000L), later.delays)

        later.runAll()
        assertEquals(1, pins)
    }

    @Test fun repeatedLossesBackOffUpToTheCap() {
        val wake = foregroundWake()
        val repinDelays = mutableListOf<Long>()

        repeat(9) {
            wake.anchorVisibilityChanged(visible = true) // pinned (again)
            wake.anchorVisibilityChanged(visible = false) // and dismissed again
            repinDelays += later.delays.last()
            later.runAll()
        }

        assertEquals(
            listOf(5_000L, 10_000L, 20_000L, 40_000L, 80_000L, 160_000L, 300_000L, 300_000L, 300_000L),
            repinDelays,
        )
        assertEquals(9, pins) // backing off, never giving up
    }

    @Test fun onlyTheLatestRePinCounts() {
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)
        wake.anchorVisibilityChanged(visible = false) // re-pin due in 5 s
        wake.standby() // pinned sooner by other means
        wake.anchorVisibilityChanged(visible = true)
        wake.anchorVisibilityChanged(visible = false) // and lost again: re-pin due in 10 s
        val pinsBefore = pins

        later.runNext() // the first, now stale, 5 s re-pin

        assertEquals(pinsBefore, pins) // it doesn't undercut the backoff
        later.runAll() // the standby ask's own check, also stale, and the 10 s re-pin
        assertEquals(pinsBefore + 1, pins)
    }

    @Test fun comingBackToTheMainScreenStartsTheBackoffAfresh() {
        val wake = foregroundWake()
        repeat(3) {
            wake.anchorVisibilityChanged(visible = true)
            wake.anchorVisibilityChanged(visible = false)
            later.runAll()
        }
        later.delays.clear()

        wake.foregrounded()
        wake.backgrounded()
        wake.anchorVisibilityChanged(visible = true)
        wake.anchorVisibilityChanged(visible = false)

        assertEquals(5_000L, later.delays.last())
    }

    @Test fun aLostAnchorIsDeafFromTheFirstLossUntilItShowsAgain() {
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)

        wake.anchorVisibilityChanged(visible = false) // dismissed: nothing hears "hey jarvis" until it's back
        assertEquals(listOf(HandsFreeStatus.Deaf(DeafReason.ANCHOR_LOST)), handsFree)

        later.runAll()
        wake.anchorVisibilityChanged(visible = true)
        assertEquals(HandsFreeStatus.Ok, handsFree.last())
    }

    @Test fun anAnchorLostOverTheMainScreenIsNotDeaf() {
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)
        wake.foregrounded()

        wake.anchorVisibilityChanged(visible = false) // expanded: the main screen listens

        assertTrue(handsFree.isEmpty())
    }

    @Test fun anAskTheAnchorNeverAnswersCountsAsALossAfterTheDelay() {
        val wake = foregroundWake()
        wake.standby() // e.g. the start was blocked: nothing ever reports the anchor
        assertEquals(listOf(10_000L), later.delays)

        later.runAll() // still unanswered after the answer wait: lost, deaf, and asked again after the backoff
        assertEquals(listOf(HandsFreeStatus.Deaf(DeafReason.ANCHOR_LOST)), handsFree)
        assertEquals(1, pins)
        assertEquals(5_000L, later.delays.last())

        later.runAll()
        assertEquals(2, pins)

        later.runAll() // unanswered again: the next re-ask backs off
        later.runAll()
        assertEquals(3, pins)
        // each ask's check (the answer wait, or the backoff once that is longer), then its re-pin at the backoff
        assertEquals(listOf(10_000L, 5_000L, 10_000L, 10_000L, 20_000L), later.delays)

        wake.anchorVisibilityChanged(visible = true)
        assertEquals(HandsFreeStatus.Ok, handsFree.last())
    }

    @Test fun anAskRightAfterHomeIsGivenLongerThanAndroidsAppSwitchHoldToBeAnswered() {
        val wake = foregroundWake()
        wake.foregrounded()
        wake.backgrounded() // Home: Android holds Jarvis's anchor start for its app-switch guard

        // A Portal gen2 pinned the anchor 5.0-5.1 s after the ask, a gen1 4.9 s: the check must come well after.
        assertTrue(later.delays.single() >= 10_000L)
    }

    @Test fun anAskTheAnchorAnswersInTimeIsNotALoss() {
        val wake = foregroundWake()
        wake.standby()
        wake.anchorVisibilityChanged(visible = true)

        later.runAll()

        assertTrue(handsFree.isEmpty())
        assertEquals(1, pins)
    }

    @Test fun anAskUnansweredWhileTheMainScreenIsInFrontDoesNotBlockTheNextOne() {
        val wake = foregroundWake()
        wake.standby()
        wake.foregrounded() // the user opened Jarvis before the anchor showed, and it never did

        later.runAll()
        assertTrue(handsFree.isEmpty()) // the main screen listens: not deaf

        wake.backgrounded()
        assertEquals(2, pins)
    }

    @Test fun handsFreeTurnedOffIsNotDeaf() {
        val wake = foregroundWake()
        repeat(2) {
            wake.anchorVisibilityChanged(visible = true)
            wake.anchorVisibilityChanged(visible = false)
        }
        assertEquals(HandsFreeStatus.Deaf(DeafReason.ANCHOR_LOST), handsFree.last())

        wake.handsFreeChanged(enabled = false)

        assertEquals(HandsFreeStatus.Ok, handsFree.last())
    }

    @Test fun aRePinDueAfterCloseAsksForNothing() {
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)
        wake.anchorVisibilityChanged(visible = false)

        wake.close()
        later.runAll()

        assertEquals(0, pins)
    }

    @Test fun handsFreeOffReleasesTheMicRemovesTheAnchorAndStopsAskingForIt() {
        model.installed = true
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)

        wake.handsFreeChanged(enabled = false)
        assertEquals(1, detector.pauses)
        assertEquals(1, unpins)

        wake.anchorVisibilityChanged(visible = false) // the anchor going away, as asked
        wake.standby()
        later.runAll()
        assertEquals(0, pins)
        assertTrue(later.delays.isEmpty())

        wake.foregrounded() // not even on the main screen: hands-free off means no wake word at all
        assertEquals(1, detector.starts)
    }

    @Test fun anAnchorThatShowsUpAfterHandsFreeWentOffIsRemoved() {
        model.installed = true
        val wake = foregroundWake()
        wake.standby()
        wake.handsFreeChanged(enabled = false) // before the anchor it asked for has shown

        wake.anchorVisibilityChanged(visible = true)

        assertEquals(1, unpins)
        assertTrue(detectors.isEmpty())
    }

    @Test fun handsFreeOnAgainAsksForTheAnchorAndListens() {
        model.installed = true
        val wake = foregroundWake()
        wake.handsFreeChanged(enabled = false)

        wake.handsFreeChanged(enabled = true)
        assertEquals(1, pins)

        wake.anchorVisibilityChanged(visible = true)
        assertEquals(1, detector.starts)
    }

    @Test fun anAnchorLostOverTheMainScreenIsAskedForWhenTheUserLeavesIt() {
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)
        wake.foregrounded() // expanding the anchor opens the main screen and finishes the anchor
        wake.anchorVisibilityChanged(visible = false)
        later.runAll()
        assertEquals(0, pins) // pinning over the main screen would push it behind the anchor's task

        wake.backgrounded()

        assertEquals(1, pins) // at once: the user just left, so this isn't fighting a dismiss
    }

    @Test fun aRePinDueWhileTheMainScreenIsInFrontWaitsForTheUserToLeaveIt() {
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)
        wake.anchorVisibilityChanged(visible = false)
        wake.foregrounded()

        later.runAll()
        assertEquals(0, pins)

        wake.backgrounded()
        assertEquals(1, pins)
    }

    @Test fun leavingTheMainScreenDoesNotAskAgainForAnAnchorAlreadyOnItsWay() {
        val wake = foregroundWake()
        wake.standby() // app start: the anchor's task briefly covers the main screen while it enters PiP
        wake.foregrounded()

        wake.backgrounded()
        assertEquals(1, pins) // a second start while it's entering PiP could expand it

        wake.anchorVisibilityChanged(visible = true)
        wake.anchorVisibilityChanged(visible = false) // once it has shown, a later loss asks again
        later.runAll()
        assertEquals(2, pins)
    }

    @Test fun standbyAsksAgainEvenIfAnEarlierAskNeverShowedTheAnchor() {
        val wake = foregroundWake()
        wake.standby() // e.g. the start was blocked: nothing ever reports the anchor

        wake.standby() // boot, the installer's kick or opening the app is the way back

        assertEquals(2, pins)
    }

    @Test fun aConversationUnderTheAnchorPausesAndReArmsAtItsEndOnlyIfTheAnchorIsStillVisible() {
        model.installed = true
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true)

        wake.conversationStarting()
        assertEquals(1, detector.pauses)
        wake.conversationEnded()
        assertEquals(2, detector.starts)

        wake.conversationStarting()
        wake.anchorVisibilityChanged(visible = false) // lost mid-conversation
        wake.conversationEnded()
        assertEquals(2, detector.starts)
    }

    @Test fun withoutTheMicNothingArmsUntilTheFirstConversationEndsWithItGranted() {
        model.installed = true
        micPermitted = false
        val wake = foregroundWake()

        wake.foregrounded()
        assertTrue(detectors.isEmpty()) // no model load for a capture that can only fail

        wake.conversationStarting() // the first conversation is what asks for the mic
        micPermitted = true
        wake.conversationEnded()
        assertEquals(1, detector.starts)
    }

    @Test fun anInstalledModelArmsOnForegroundPausesOnBackgroundAndResumesTheSameDetector() {
        model.installed = true
        val wake = foregroundWake()

        wake.foregrounded()
        assertEquals(model.dir, detector.dir)
        assertEquals(1, detector.starts)

        wake.backgrounded()
        assertEquals(1, detector.pauses)
        assertFalse(detector.closed) // the model stays loaded

        wake.foregrounded()
        assertEquals(1, detectors.size) // resumed, not rebuilt
        assertEquals(2, detector.starts)
        assertEquals(0, model.installs)
    }

    @Test fun aFirstRunDownloadsOnceThenArms() {
        val wake = foregroundWake()

        wake.foregrounded()
        wake.foregrounded() // a second foreground during the download starts nothing
        assertEquals(listOf(ModelSetup.Downloading(0f)), setups)
        io.runAll()
        assertEquals(1, model.installs)
        assertEquals(listOf(ModelSetup.Downloading(0f)), setups) // progress waits for main

        main.runAll()
        assertEquals(listOf(ModelSetup.Downloading(0f), ModelSetup.Downloading(0.5f), ModelSetup.Idle), setups)
        assertEquals(1, detector.starts)
    }

    @Test fun aDownloadFinishingOffScreenDoesNotArmUntilTheNextForeground() {
        val wake = foregroundWake()
        wake.foregrounded()
        wake.backgrounded()
        io.runAll()
        main.runAll()
        assertTrue(detectors.isEmpty())

        wake.foregrounded()
        assertEquals(1, detector.starts)
        assertEquals(1, model.installs)
    }

    @Test fun aDownloadFinishingDuringAConversationArmsWhenItEnds() {
        val wake = foregroundWake()
        wake.foregrounded()
        wake.conversationStarting()
        io.runAll()
        main.runAll()
        assertTrue(detectors.isEmpty())

        wake.conversationEnded()
        assertEquals(1, detector.starts)
    }

    @Test fun offlineSkipsTheDownloadQuietlyWithoutCountingAnAttempt() {
        model.failNext(2)
        online = false
        val wake = foregroundWake()

        repeat(5) {
            wake.backgrounded()
            wake.foregrounded()
        } // more offline visits than the retry limit
        assertTrue(io.isEmpty())
        assertTrue(setups.isEmpty())

        online = true
        repeat(3) {
            // two failures and a success still fit: no offline visit was counted
            wake.backgrounded()
            wake.foregrounded()
            io.runAll()
            main.runAll()
        }
        assertEquals(3, model.installs)
        assertEquals(1, detector.starts)
    }

    @Test fun threeFailedDownloadsEachShowFailedThenItGivesUp() {
        model.failNext(3)
        val wake = foregroundWake()

        repeat(3) {
            wake.backgrounded()
            wake.foregrounded()
            io.runAll()
            main.runAll()
            assertEquals(ModelSetup.Failed, setups.last())
        }
        setups.clear()

        wake.backgrounded()
        wake.foregrounded()
        wake.conversationStarting()
        wake.conversationEnded()
        assertTrue(io.isEmpty())
        assertTrue(setups.isEmpty())
        assertEquals(3, model.installs)
        assertTrue(detectors.isEmpty())
    }

    @Test fun aSuccessfulDownloadResetsTheFailureCount() {
        model.failNext(2)
        val wake = foregroundWake()
        repeat(3) {
            // fail, fail, succeed
            wake.backgrounded()
            wake.foregrounded()
            io.runAll()
            main.runAll()
        }
        assertEquals(ModelSetup.Idle, setups.last())

        model.delete() // e.g. a load failure deleted it; two more failures now still don't give up
        model.failNext(2)
        repeat(3) {
            wake.backgrounded()
            wake.foregrounded()
            io.runAll()
            main.runAll()
        }
        assertEquals(6, model.installs)
        assertEquals(ModelSetup.Idle, setups.last())
    }

    @Test fun aModelThatWontLoadIsReDownloadedOnceThenGivenUp() {
        model.installed = true
        val wake = foregroundWake()
        wake.foregrounded()

        detectors[0].reportsUnavailable()
        main.runAll()
        assertTrue(detectors[0].closed) // releases the mic the failed load opened
        assertEquals(1, model.deletes)
        io.runAll()
        main.runAll()
        assertEquals(1, model.installs) // a fresh copy, then armed on a new detector
        assertEquals(1, detectors[1].starts)

        setups.clear()
        detectors[1].reportsUnavailable()
        main.runAll()
        assertEquals(2, model.deletes)
        assertEquals(listOf(ModelSetup.Failed), setups)
        assertTrue(io.isEmpty())

        detectors[1].reportsUnavailable() // a repeated report after giving up does nothing
        main.runAll()
        wake.backgrounded()
        wake.foregrounded()
        assertEquals(2, model.deletes)
        assertEquals(listOf(ModelSetup.Failed), setups)
        assertEquals(2, detectors.size)
        assertEquals(1, model.installs)
    }

    @Test fun aWakePausesBeforeHandingOffAndReArmsWhenTheConversationEnds() {
        model.installed = true
        val wake = foregroundWake()
        wake.foregrounded()

        detector.hears()
        assertEquals(0, wakes) // delivered on main
        main.runAll()
        assertEquals(listOf("pause", "onWake"), events)

        wake.conversationStarting() // the service's usual call — a harmless repeat
        wake.conversationEnded()
        assertEquals(2, detector.starts)
        assertEquals(1, detectors.size)
    }

    @Test fun aRefusedTriggerReArmsOnScreenButNotInTheBackground() {
        model.installed = true
        val wake = foregroundWake()
        wake.foregrounded()

        wake.conversationStarting()
        wake.conversationEnded() // refused: nothing opened
        assertEquals(2, detector.starts)

        wake.backgrounded()
        wake.conversationStarting()
        wake.conversationEnded()
        assertEquals(2, detector.starts)
    }

    @Test fun closeReleasesTheDetectorAndNothingArmsAfterwards() {
        model.installed = true
        val wake = foregroundWake()
        wake.foregrounded()

        wake.close()
        assertTrue(detector.closed)

        wake.foregrounded()
        wake.conversationEnded()
        detector.hears() // a wake already in flight from the capture thread
        main.runAll()
        assertEquals(1, detectors.size)
        assertEquals(1, detector.starts)
        assertEquals(0, wakes)
    }

    @Test fun aDownloadLandingAfterCloseArmsNothing() {
        val wake = foregroundWake()
        wake.foregrounded()
        wake.close()
        io.runAll()
        main.runAll()
        assertTrue(detectors.isEmpty())
    }

    @Test fun aDroppedCaptureRetriesStartOnceAfterADelayThenWaitsForTheNextArm() {
        model.installed = true
        val wake = foregroundWake()
        wake.foregrounded()

        detector.loses(CaptureLoss.Dropped("device died"))
        main.runAll()
        assertEquals(1, detector.starts) // not inline: the retry waits ~1 s
        assertEquals(listOf(1_000L), later.delays)
        later.runAll()
        assertEquals(2, detector.starts)

        detector.loses(CaptureLoss.Dropped("device died again")) // the retry dropped too: only once
        main.runAll()
        later.runAll()
        assertEquals(2, detector.starts)

        wake.conversationStarting()
        wake.conversationEnded() // the next arm restarts, and earns a fresh retry
        assertEquals(3, detector.starts)
        detector.loses(CaptureLoss.Dropped("device died a third time"))
        main.runAll()
        later.runAll()
        assertEquals(4, detector.starts)
    }

    @Test fun aSilencedCaptureRetriesStartOnceAfterADelayThenWaitsForTheNextArm() {
        model.installed = true
        val wake = foregroundWake()
        wake.foregrounded()

        detector.loses(CaptureLoss.Silenced("digital silence for 2000ms"))
        main.runAll()
        assertEquals(listOf(1_000L), later.delays)
        later.runAll()
        assertEquals(2, detector.starts)

        detector.loses(CaptureLoss.Silenced("digital silence for 2000ms")) // the retry came back silent too
        main.runAll()
        later.runAll()
        assertEquals(2, detector.starts)

        wake.backgrounded()
        wake.foregrounded() // the next arm restarts, and earns a fresh retry
        assertEquals(3, detector.starts)
        detector.loses(CaptureLoss.Silenced("digital silence for 2000ms"))
        main.runAll()
        later.runAll()
        assertEquals(4, detector.starts)
    }

    @Test fun aSilencedCaptureTheRetryCantRecoverIsDeafUntilTheNextArm() {
        model.installed = true
        val wake = foregroundWake()
        wake.anchorVisibilityChanged(visible = true) // counts as foreground, yet the Portal silences the mic

        detector.loses(CaptureLoss.Silenced("digital silence for 2000ms"))
        main.runAll()
        later.runAll()
        assertEquals(2, detector.starts) // the capture drop retry first
        assertTrue(handsFree.isEmpty())

        detector.loses(CaptureLoss.Silenced("digital silence for 2000ms")) // the retry was silenced too
        main.runAll()
        assertEquals(listOf(HandsFreeStatus.Deaf(DeafReason.MIC_SILENCED)), handsFree)

        wake.conversationStarting()
        wake.conversationEnded() // the next arm tries the mic afresh
        assertEquals(HandsFreeStatus.Ok, handsFree.last())
    }

    @Test fun aDroppedCaptureTheRetryCantRecoverIsNotReportedAsDeaf() {
        model.installed = true
        val wake = foregroundWake()
        wake.foregrounded()

        repeat(2) {
            detector.loses(CaptureLoss.Dropped("device died"))
            main.runAll()
            later.runAll()
        }

        assertTrue(handsFree.isEmpty()) // a device fault, not the Portal's policy: the next arm retries it
    }

    @Test fun aRetryDueAfterTheMicWasReleasedStartsNothing() {
        model.installed = true
        val wake = foregroundWake()
        wake.foregrounded()

        detector.loses(CaptureLoss.Dropped("device died"))
        main.runAll()
        wake.backgrounded()
        later.runAll()
        assertEquals(1, detector.starts)
    }

    @Test fun aNotGrantedLossWaitsForTheNextArm() {
        model.installed = true
        val wake = foregroundWake()
        wake.foregrounded()

        detector.loses(CaptureLoss.NotGranted("mic busy"))
        main.runAll()
        assertTrue(later.delays.isEmpty())
        assertEquals(1, detector.starts)

        wake.backgrounded()
        wake.foregrounded()
        assertEquals(2, detector.starts)
    }

    /** An in-memory [WakeModelStore]; each scripted result is used by one [install], then installs succeed. */
    private class FakeWakeModelStore : WakeModelStore {
        var installed = false
        var installs = 0
        var deletes = 0
        private val results = ArrayDeque<Boolean>()

        override val dir = File("wake-model")

        fun failNext(times: Int) = repeat(times) { results.add(false) }

        override fun isInstalled() = installed

        override fun install(onProgress: (Float) -> Unit): Boolean {
            installs++
            onProgress(0.5f)
            val ok = results.pollFirst() ?: true
            installed = ok
            return ok
        }

        override fun delete() {
            deletes++
            installed = false
        }
    }

    /** Records what [ForegroundWake] asks of it; the test fires its wake or reports it unavailable. */
    private class FakeDetector(
        val dir: File,
        private val listener: Detector.Listener,
        private val events: MutableList<String>,
    ) : Detector {
        var starts = 0
        var pauses = 0
        var closed = false

        override fun start() {
            starts++
        }

        override fun pause() {
            pauses++
            events += "pause"
        }

        override fun close() {
            closed = true
        }

        fun hears() = listener.onWake()

        fun reportsUnavailable() = listener.onUnavailable()

        fun loses(loss: CaptureLoss) = listener.onCaptureLost(loss)
    }

    /** Records each delay and runs the delayed tasks only when the test says so. */
    private class DelayedExecutor : (Long, Runnable) -> Unit {
        val delays = mutableListOf<Long>()
        private val queue = ArrayDeque<Runnable>()

        override fun invoke(delayMs: Long, task: Runnable) {
            delays += delayMs
            queue.add(task)
        }

        /** Runs the tasks due so far; ones they schedule wait for the next call, as a later delay would. */
        fun runAll() = repeat(queue.size) { queue.removeFirst().run() }

        fun runNext() = queue.removeFirst().run()
    }

    /** Runs a task only when the test says so. */
    private class SteppedExecutor : Executor {
        private val queue = ArrayDeque<Runnable>()

        override fun execute(command: Runnable) {
            queue.add(command)
        }

        fun isEmpty() = queue.isEmpty()

        fun runAll() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }
}
