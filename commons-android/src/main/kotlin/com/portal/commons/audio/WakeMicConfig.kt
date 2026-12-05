package com.portal.commons.audio

import com.portal.commons.DebugLog
import java.io.File

/**
 * Configuration for [WakeMicEngine]: the [modelDir] its one wake detector loads to listen for "hey jarvis".
 *
 * **Threading contract** (consumer callbacks):
 * - [onWake] — **capture thread** (the engine's `wake-capture` thread). Invoked synchronously on a match so
 *   the consumer can pause capture with minimum latency (~one frame) before it hands the mic to a conversation.
 *   Post to your service's main thread before touching UI or other capture state.
 * - [onReady], [onUnavailable], [onCaptureLost] — **main thread**. The engine always posts these to the main looper
 *   and never runs them inline, even when the event happens on the main thread, so none runs inside a call you are
 *   making to the engine (its constructor included). Consumers can update service/UI state directly. None is
 *   delivered after [WakeMicEngine.close], including ones already posted.
 * - [beforeMicAcquire] — **caller thread** of [WakeMicEngine.start], synchronously before the mic is opened.
 */
data class WakeMicConfig(
    /** The **wake model** (see `GLOSSARY.md`): a complete, already-unpacked Vosk model on disk. */
    val modelDir: File,
    val wakeHandoffCooldownMs: Long = DEFAULT_WAKE_HANDOFF_COOLDOWN_MS,
    val onWake: (WakeEvent) -> Unit,
    /** The wake model has loaded and the first Decoder is built: wakes can arise from now on. */
    val onReady: () -> Unit = {},
    /**
     * The wake model failed to load, or its first Decoder couldn't be built. The engine never wakes after it.
     */
    val onUnavailable: () -> Unit = {},
    /**
     * A [CaptureLoss] (see **Capture loss** in `GLOSSARY.md`). The engine is then idle, as after a pause, and never
     * retries on its own: retry by calling [WakeMicEngine.start].
     */
    val onCaptureLost: (CaptureLoss) -> Unit = {},
    val beforeMicAcquire: () -> Unit = {},
    val log: (String) -> Unit = DebugLog::log,
) {
    companion object {
        /**
         * The handoff cooldown: for this long after a wake is delivered the wake detector is fed no frames, so no
         * second wake arises, covering the gap until the consumer pauses capture to hand the mic to the conversation.
         */
        const val DEFAULT_WAKE_HANDOFF_COOLDOWN_MS = 1_500L
    }
}
