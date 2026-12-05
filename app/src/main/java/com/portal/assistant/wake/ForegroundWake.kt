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
 * anchor through [pinAnchor]. The host only tells it what happened (main screen and anchor visibility, standby,
 * conversations, close) and gets a wake back through [onWake].
 *
 * It asks for the anchor when the resident service comes up to [standby] and the anchor isn't visible. It may arm
 * only when not given up, counting as foreground, not in a conversation and the mic is permitted; it pauses the
 * detector when Jarvis stops counting as foreground. Arming
 * downloads the model first if it isn't installed (once at a time, skipped quietly offline); the detector is built on
 * the first arm and kept, paused not closed, between arms so re-arming is instant. Giving up — after
 * [MAX_MODEL_DOWNLOAD_ATTEMPTS] failed downloads, or a model that still won't load after one fresh copy — lasts for
 * the process, so a doomed setup doesn't re-fetch or grab the mic on every foreground.
 *
 * A capture loss while armed goes to [CaptureDropRetry]: "dropped" or "silenced" retries [Detector.start] once after a
 * short delay, "not granted" waits for the next arm — coming to foreground or [conversationEnded].
 *
 * Every call and callback runs on the main thread: the download runs on [io], and its progress and result, like
 * the detector's callbacks, come back through [main]; the drop retry runs through [later] (main, after a delay).
 */
// Every collaborator is an injected seam (platform checks, model, detector factory, executors, callbacks), so the
// unit tests drive it without Android; both call sites pass them by name. One class owns every foreground-wake rule
// (the spec's "no second rules class"): its public calls are the host's inputs, the rest is the lifecycle they drive.
@Suppress("LongParameterList", "TooManyFunctions")
class ForegroundWake(
    private val micPermitted: () -> Boolean,
    private val online: () -> Boolean,
    private val model: WakeModelStore,
    private val detectors: (modelDir: File, listener: Detector.Listener) -> Detector,
    private val io: Executor,
    private val main: Executor,
    later: (delayMs: Long, task: Runnable) -> Unit,
    private val onWake: (wakeId: String) -> Unit,
    private val onSetup: (ModelSetup) -> Unit,
    private val pinAnchor: () -> Unit,
) : ConversationWake {
    private var onScreen = false
    private var anchorVisible = false
    private var inConversation = false
    private var closed = false
    private var detector: Detector? = null
    private var downloading = false
    private var failedDownloads = 0
    private var reloadTried = false // the delete + re-download recovery runs once per process
    private var gaveUp = false
    private val dropRetry = CaptureDropRetry(later)

    // Every report hops to main.
    private val listener = object : Detector.Listener {
        override fun onWake(wakeId: String) = main.execute { heard(wakeId) }

        override fun onUnavailable() = main.execute { modelFailedToLoad() }

        override fun onCaptureLost(loss: CaptureLoss) =
            main.execute { if (!closed) dropRetry.lost(loss) { if (mayArm) startDetector() } }
    }

    // Jarvis counts as foreground: the main screen is resumed or the PiP anchor is visible.
    private val countsAsForeground get() = onScreen || anchorVisible
    private val mayArm get() = !closed && !gaveUp && countsAsForeground && !inConversation

    /**
     * The resident service came up to standby (boot, install, app start): ask for the PiP anchor unless it's already
     * visible — asking while it's pinned would expand it.
     */
    fun standby() {
        if (!closed && !anchorVisible) pinAnchor()
    }

    /**
     * The PiP anchor became visible (Jarvis counts as foreground even with another app in front) or stopped being
     * visible (dismissed, hidden or finished).
     */
    fun anchorVisibilityChanged(visible: Boolean) = foregroundChanged { anchorVisible = visible }

    /** The main screen was resumed. */
    fun foregrounded() = foregroundChanged { onScreen = true }

    /** The main screen was paused. */
    fun backgrounded() = foregroundChanged { onScreen = false }

    /**
     * Arms when Jarvis starts counting as foreground; releases the mic (a background capture is silenced anyway) but
     * keeps the model loaded when it stops. A change that leaves it where it was (the anchor shown over the resumed
     * main screen) does neither.
     */
    private inline fun foregroundChanged(change: () -> Unit) {
        val was = countsAsForeground
        change()
        when {
            countsAsForeground && !was -> armIfAllowed()
            !countsAsForeground && was -> pauseDetector()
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

    private fun armIfAllowed() {
        if (!mayArm) return
        when {
            // Don't load the model for a capture that can only fail. The first conversation is what asks for the
            // mic, so its end re-arms.
            !micPermitted() -> DebugLog.log("foreground detection skipped — RECORD_AUDIO not granted yet")

            !model.isInstalled() -> download()

            else -> {
                dropRetry.armed()
                startDetector()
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

    private fun heard(wakeId: String) {
        if (closed) return
        pauseDetector()
        onWake(wakeId)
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
    }
}
