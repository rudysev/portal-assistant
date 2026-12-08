package com.portal.assistant.wake

import com.portal.assistant.service.ConversationWake
import com.portal.commons.DebugLog
import com.portal.commons.audio.CaptureLoss
import java.io.File
import java.util.concurrent.Executor

/**
 * **Foreground wake**: Jarvis listening for "hey jarvis" itself, on every Portal, only while Jarvis **counts as
 * foreground** — its main screen is resumed or the **PiP anchor** is visible (the Portal's audio policy silences the
 * mic of an app with no visible activity, on gen2 and on current gen1 firmware alike). Owns the whole lifecycle: the
 * [Detector], the one-time [WakeModelStore] download, the setup status, the retry/give-up rules and asking for the
 * anchor through [pinAnchor] (and away through [unpinAnchor]). The host only tells it what happened (main screen and
 * anchor visibility, sleep, standby, the hands-free setting, calls, conversations, close) and gets a wake back through
 * [onWake] and deafness through [onHandsFreeStatus].
 *
 * While hands-free is on it asks for the anchor whenever it isn't visible and the main screen isn't in front: at
 * [standby], on leaving the main screen, and after a loss — after a delay that backs off on repeated losses, up to a
 * cap. An ask the anchor doesn't answer within the re-pin delay counts as a loss too. Away from the main screen a loss
 * is reported as deaf until the anchor shows again or the main screen comes back. Hands-free off releases the mic,
 * removes the anchor and stops asking. It may arm only when hands-free is on, not given up, counting as foreground,
 * not in a conversation or a call, and the mic is permitted; it pauses the detector when Jarvis stops counting as
 * foreground or a call starts.
 * Arming downloads the model first if it isn't installed (once at a time, skipped quietly offline); the detector is
 * built on the first arm and kept, paused not closed, between arms so re-arming is instant. Giving up — after
 * [MAX_MODEL_DOWNLOAD_ATTEMPTS] failed downloads, or a model that still won't load after one fresh copy — lasts for
 * the process, so a doomed setup doesn't re-fetch or grab the mic on every foreground.
 *
 * While the Portal sleeps ([sleepChanged]) Jarvis keeps counting as foreground if it did when it fell asleep, and
 * asks for nothing; waking settles it (see [sleepChanged]).
 *
 * A capture loss while armed goes to [CaptureDropRetry]: "dropped" or "silenced" retries [Detector.start] once after a
 * short delay, "not granted" waits for the next arm — coming to foreground or [conversationEnded]. A silence the retry
 * can't recover while Jarvis counts as foreground is reported as deaf until the next arm.
 *
 * Every call and callback runs on the main thread: the download runs on [io], and its progress and result, like
 * the detector's callbacks, come back through [main]; the drop retry and the re-pin run through [later] (main, after a
 * delay).
 */
// Every collaborator is an injected seam (platform checks, model, detector factory, executors, callbacks), so the
// unit tests drive it without Android; both call sites pass them by name. One class owns every foreground-wake rule
// (CLAUDE.md, ADR 0004): its public calls are the host's inputs, the rest is the lifecycle they drive.
@Suppress("LongParameterList", "TooManyFunctions")
class ForegroundWake(
    private var handsFree: Boolean,
    private val micPermitted: () -> Boolean,
    private val online: () -> Boolean,
    private val model: WakeModelStore,
    private val detectors: (modelDir: File, listener: Detector.Listener) -> Detector,
    private val io: Executor,
    private val main: Executor,
    private val later: (delayMs: Long, task: Runnable) -> Unit,
    private val onWake: () -> Unit,
    private val onSetup: (ModelSetup) -> Unit,
    private val onHandsFreeStatus: (HandsFreeStatus) -> Unit,
    private val pinAnchor: () -> Unit,
    private val unpinAnchor: () -> Unit,
) : ConversationWake {
    private var onScreen = false
    private var anchorVisible = false
    private var inConversation = false
    private var inCall = false // a phone or video call is ringing or active: the call owns the mic
    private var closed = false
    private var detector: Detector? = null
    private var downloading = false
    private var failedDownloads = 0
    private var reloadTried = false // the delete + re-download recovery runs once per process
    private var gaveUp = false
    private var anchorLosses = 0 // in a row, for the re-pin backoff
    private var anchorDeaf = false // the re-pin is backing off; cleared when the anchor shows again
    private var micDeaf = false // silenced past the retry while foreground; cleared by the next arm
    private var reported: HandsFreeStatus = HandsFreeStatus.Ok
    private var repinId = 0 // bumped by every scheduled re-pin, so only the latest one runs
    private var pinAsked = false // asked for, not shown yet: asking again while it enters PiP could expand it
    private var asleep = false // the screen is off or a dream shows: every stack sleeps, its activities stop
    private var heldAsleep = false // counted as foreground when it fell asleep: still counts until it settles at wake
    private val dropRetry = CaptureDropRetry(later)

    // Every report hops to main.
    private val listener = object : Detector.Listener {
        override fun onWake() = main.execute { heard() }

        override fun onUnavailable() = main.execute { modelFailedToLoad() }

        override fun onCaptureLost(loss: CaptureLoss) = main.execute { if (!closed) captureLost(loss) }
    }

    // Jarvis counts as foreground: the main screen is resumed or the PiP anchor is visible, or one of them was when
    // the Portal fell asleep (the sleeping stack stops it, but the Portal keeps the mic of a UID foreground at sleep).
    private val countsAsForeground get() = onScreen || anchorVisible || heldAsleep
    private val mayArm get() = !closed && handsFree && !gaveUp && countsAsForeground && !inConversation && !inCall

    // Asking while the anchor is visible would expand it; asking over the main screen would push the main screen
    // behind the anchor's task (and the user doesn't need it there): leaving the main screen asks instead. Asking
    // while asleep is refused (the sleeping stack pauses the new activity before it can enter PiP) and tears down the
    // still-pinned anchor; asking while held after wake would do the same to the anchor about to start again.
    private val mayPin get() = !closed && handsFree && !anchorVisible && !onScreen && !asleep && !heldAsleep

    /**
     * The resident service came up to standby (boot, install, app start): ask for the PiP anchor unless it's already
     * visible, the main screen is in front or hands-free is off. Ignores an earlier ask that never showed the anchor:
     * if that start was blocked, standby is the way back.
     */
    fun standby() {
        if (mayPin) askForAnchor()
    }

    /**
     * The user turned hands-free "hey jarvis" (Settings) off — release the mic and remove the anchor at once, stop
     * asking for it; that's the user's choice, not deaf — or on again: listen and ask for the anchor afresh.
     */
    fun handsFreeChanged(enabled: Boolean) {
        if (enabled == handsFree) return
        handsFree = enabled
        if (enabled) {
            armIfAllowed()
            if (mayPin) askForAnchor()
            return
        }
        pauseDetector()
        if (anchorVisible) unpinAnchor()
        anchorLosses = 0
        anchorDeaf = false
        micDeaf = false
        reportHandsFree()
    }

    /**
     * The PiP anchor became visible (Jarvis counts as foreground even with another app in front) or stopped being
     * visible (dismissed, hidden by another app's PiP, expanded or finished). Losing it away from the main screen
     * asks for it again after a backing-off delay ([repinLater]); its coming back clears that deafness.
     */
    fun anchorVisibilityChanged(visible: Boolean) {
        pinAsked = false
        val lost = anchorVisible && !visible
        foregroundChanged { anchorVisible = visible }
        if (visible) anchorDeaf = false
        when {
            visible && !handsFree && !closed -> unpinAnchor()

            // asked for before hands-free went off
            lost && mayPin -> repinLater()
        }
        reportHandsFree()
    }

    /**
     * The main screen was resumed. The user came back to Jarvis: the anchor's backoff starts afresh, so a later loss
     * waits only the base delay again, and a lost anchor isn't deaf any more (the main screen listens; leaving it asks
     * for the anchor). Expanding the anchor reports its stop before or after this resume, either order on a gen2.
     */
    fun foregrounded() {
        anchorLosses = 0
        anchorDeaf = false
        foregroundChanged { onScreen = true }
        reportHandsFree()
    }

    /**
     * The main screen was paused: ask for the anchor at once if it isn't there (expanding it opened the main screen
     * and finished it) and an ask isn't already on its way.
     */
    fun backgrounded() {
        foregroundChanged { onScreen = false }
        if (mayPin && !pinAsked) askForAnchor()
    }

    /**
     * The Portal fell asleep (screen off, or a dream showing) or woke. Falling asleep while counting as foreground
     * keeps counting: the sleeping stack stops the anchor and the main screen, but leaves the anchor pinned and the mic
     * unsilenced, so those stops pause nothing, lose nothing and ask for nothing. Waking waits up to [ANSWER_WAIT_MS]
     * for the anchor or the main screen to start again; if neither does, the anchor is lost ([repinLater]). Waking
     * with nothing held (the anchor was lost before) asks for the anchor at once.
     */
    fun sleepChanged(asleep: Boolean) {
        if (asleep == this.asleep) return
        this.asleep = asleep
        if (asleep) {
            if (countsAsForeground && !heldAsleep) {
                heldAsleep = true
                DebugLog.log("asleep: keeping foreground")
            }
            return
        }
        if (onScreen || anchorVisible) {
            heldAsleep = false
        } else if (heldAsleep) {
            val id = ++repinId
            later(ANSWER_WAIT_MS) { if (id == repinId && !this.asleep && heldAsleep) wokeWithoutForeground() }
        } else if (mayPin && !pinAsked) {
            askForAnchor()
        }
    }

    /** Awake, and neither the anchor nor the main screen started again: the anchor is lost. */
    private fun wokeWithoutForeground() {
        DebugLog.log("awake: the PiP anchor didn't start again")
        foregroundChanged { heldAsleep = false }
        if (mayPin) repinLater()
        reportHandsFree()
    }

    /**
     * Arms when Jarvis starts counting as foreground; releases the mic (a background capture is silenced anyway) but
     * keeps the model loaded when it stops. A change that leaves it where it was (the anchor shown over the resumed
     * main screen) does neither.
     */
    private inline fun foregroundChanged(change: () -> Unit) {
        val was = countsAsForeground
        change()
        if (!asleep && (onScreen || anchorVisible)) heldAsleep = false // awake, and it started again
        when {
            countsAsForeground && !was -> armIfAllowed()
            !countsAsForeground && was -> pauseDetector()
        }
    }

    /**
     * A call (phone or video, ringing or active) started or ended. A call always wins the mic: while one is on, the
     * detector is paused and nothing arms it; when it ends, it re-arms if allowed. Not deafness: the user is on a
     * call, and the hands-free status doesn't change.
     */
    fun callChanged(inCall: Boolean) {
        if (inCall == this.inCall) return
        this.inCall = inCall
        if (inCall) {
            DebugLog.log("call started → wake mic released")
            pauseDetector()
        } else {
            DebugLog.log("call ended → wake may re-arm")
            armIfAllowed()
        }
    }

    /** The conversation is about to open its mic — the single slot — so stop listening first. */
    override fun conversationStarting() {
        inConversation = true
        pauseDetector()
    }

    /** A conversation ended, or a Trigger was refused before one opened: re-arm if still on screen. */
    override fun conversationEnded() {
        inConversation = false
        armIfAllowed()
    }

    fun close() {
        closed = true
        detector?.close()
        detector = null
    }

    /**
     * The anchor is gone away from the main screen, so nothing hears "hey jarvis": deaf until it shows again. Asks for
     * it again after [REPIN_DELAY_MS], doubling per loss in a row up to [MAX_REPIN_DELAY_MS]. Only the latest re-pin
     * runs, and only if the anchor is still wanted then.
     */
    private fun repinLater() {
        val delayMs = repinDelayMs()
        anchorLosses++
        anchorDeaf = true
        val id = ++repinId
        DebugLog.log("PiP anchor lost → re-pin in ${delayMs}ms (loss $anchorLosses in a row)")
        later(delayMs) { if (id == repinId && mayPin && !pinAsked) askForAnchor() }
    }

    /**
     * Asks for the anchor, and checks back after [ANSWER_WAIT_MS] or the current re-pin delay, whichever is longer:
     * an ask still unanswered then (the start was
     * blocked, or the anchor finished before it showed) is a loss, so it stops holding off later asks and, away from
     * the main screen, backs off and re-asks through [repinLater]. Over the main screen it just lapses: leaving the
     * main screen asks afresh.
     */
    private fun askForAnchor() {
        pinAsked = true
        val id = ++repinId
        DebugLog.log("asking for the PiP anchor")
        pinAnchor()
        later(maxOf(ANSWER_WAIT_MS, repinDelayMs())) {
            if (id != repinId || !pinAsked) return@later
            pinAsked = false
            DebugLog.log("PiP anchor ask unanswered")
            if (mayPin) {
                repinLater()
                reportHandsFree()
            }
        }
    }

    private fun repinDelayMs() =
        (REPIN_DELAY_MS shl anchorLosses.coerceAtMost(MAX_BACKOFF_SHIFT)).coerceAtMost(MAX_REPIN_DELAY_MS)

    /** Tells the host when hands-free starts or stops being deaf; hands-free off is never deaf. */
    private fun reportHandsFree() {
        val status = when {
            anchorDeaf -> HandsFreeStatus.Deaf(DeafReason.ANCHOR_LOST)
            micDeaf -> HandsFreeStatus.Deaf(DeafReason.MIC_SILENCED)
            else -> HandsFreeStatus.Ok
        }
        if (status == reported) return
        reported = status
        DebugLog.log("hands-free status → $status")
        onHandsFreeStatus(status)
    }

    private fun armIfAllowed() {
        if (!mayArm) return
        when {
            // Don't load the model for a capture that can only fail. The first conversation is what asks for the
            // mic, so its end re-arms.
            !micPermitted() -> DebugLog.log("foreground detection skipped — RECORD_AUDIO not granted yet")

            !model.isInstalled() -> download()

            else -> {
                dropRetry.armed()
                micDeaf = false
                startDetector()
                reportHandsFree()
            }
        }
    }

    private fun startDetector() {
        val armed = detector ?: detectors(model.dir, listener).also { detector = it }
        dropRetry.captureChanged()
        armed.start()
    }

    private fun pauseDetector() {
        dropRetry.captureChanged()
        detector?.pause()
    }

    /**
     * A capture loss goes to the drop retry. A silence it can't recover while Jarvis counts as foreground is the
     * Portal's policy silencing us anyway: deaf, until the next arm tries the mic afresh. A drop it can't recover is a
     * device fault, not deafness, and just waits for the next arm.
     */
    private fun captureLost(loss: CaptureLoss) = dropRetry.lost(
        loss,
        retry = { if (mayArm) startDetector() },
        exhausted = {
            if (loss is CaptureLoss.Silenced && countsAsForeground) {
                micDeaf = true
                reportHandsFree()
            }
        },
    )

    private fun heard() {
        if (closed) return
        pauseDetector()
        onWake()
    }

    /**
     * The installed model failed to load: corrupt, or an incompatible format. Close the failed detector (it opened the
     * mic to buffer while loading), delete the model and re-arm, which fetches a fresh copy — once. If that copy fails
     * too, delete it and give up.
     */
    private fun modelFailedToLoad() {
        if (closed || gaveUp) return
        detector?.close()
        detector = null
        if (reloadTried) {
            gaveUp = true
            model.delete()
            onSetup(ModelSetup.Failed)
            DebugLog.log("wake model load failed again — giving up foreground detection this session")
            return
        }
        reloadTried = true
        DebugLog.log("wake model load failed → deleting for re-download")
        model.delete()
        armIfAllowed()
    }

    /** The model isn't in the APK: fetch it once, then arm if still allowed. */
    private fun download() {
        if (downloading) return
        // Offline isn't a failed attempt: a later foreground with network still downloads.
        if (!online()) {
            DebugLog.log("wake model not downloaded and offline — foreground detection off for now")
            return
        }
        downloading = true
        DebugLog.log("wake model missing → downloading (first run)")
        onSetup(ModelSetup.Downloading(0f))
        io.execute {
            val ok = model.install { progress -> main.execute { onSetup(ModelSetup.Downloading(progress)) } }
            main.execute {
                downloading = false
                if (ok) {
                    failedDownloads = 0
                    onSetup(ModelSetup.Idle)
                    armIfAllowed()
                } else {
                    onSetup(ModelSetup.Failed)
                    if (++failedDownloads >= MAX_MODEL_DOWNLOAD_ATTEMPTS) {
                        gaveUp = true
                        DebugLog.log("wake model download failed $failedDownloads× — giving up this session")
                    }
                }
            }
        }
    }

    private companion object {
        // Failed downloads tolerated per process: a transient network blip gets a few foreground retries, a
        // permanently failing install (bad layout, silently truncated response) stops re-fetching.
        const val MAX_MODEL_DOWNLOAD_ATTEMPTS = 3

        // Re-pin after the anchor is lost away from the main screen. Not instant: a closed anchor popping straight
        // back reads as the close not working and fights a user who keeps dismissing it, and it lets the PiP close
        // finish and its stop report land. 5 s keeps one accidental dismiss or a brief swap with another app's PiP to
        // a short deaf gap, the cost of the delay.
        const val REPIN_DELAY_MS = 5_000L

        // How long an ask may go unanswered before it counts as a loss. An ask normally pins within about 1 s, but
        // right after Home Android holds the start for its app-switch guard (5 s): the anchor then showed 4.9 s after
        // the ask on a gen1 and 5.0-5.1 s on a gen2, which a 5 s check lost, counting a pinning anchor as lost. 10 s
        // clears that hold with room for a slow resume; the cost is only a later re-ask when a start is truly blocked.
        const val ANSWER_WAIT_MS = 10_000L

        // The backoff doubles per loss in a row (5, 10, 20 … s) up to 5 min: the longest a user who dismissed it
        // repeatedly waits for "hey jarvis" to come back on its own, and at most one anchor-vs-other-PiP swap per
        // 5 min when another app holds PiP. Coming back to the main screen resets it.
        const val MAX_REPIN_DELAY_MS = 300_000L
        const val MAX_BACKOFF_SHIFT = 6 // 5 s << 6 = 320 s, already past the cap: stops the shift overflowing
    }
}
