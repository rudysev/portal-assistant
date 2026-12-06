package com.portal.assistant.wake

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Foreground wake's one-time model setup, as the idle home shows it. */
sealed interface ModelSetup {
    /** Nothing to show: model installed/downloaded. */
    data object Idle : ModelSetup

    /** The one-time model download is in flight; [progress] is 0f–1f. */
    data class Downloading(val progress: Float) : ModelSetup

    /** Setup didn't finish (a failed download, or a model that won't load); a Mic tap still works. */
    data object Failed : ModelSetup
}

/** Whether hands-free "hey jarvis" can hear, as the idle home shows it. */
sealed interface HandsFreeStatus {
    /** Nothing to show: listening whenever Jarvis counts as foreground, or hands-free turned off (not deaf). */
    data object Ok : HandsFreeStatus

    /** Hands-free is on but deaf for [reason]; a Mic tap still works. */
    data class Deaf(val reason: DeafReason) : HandsFreeStatus
}

/** Why hands-free is deaf. */
enum class DeafReason {
    /**
     * The PiP anchor is gone away from the main screen (dismissed, another app's PiP took its place, or an ask for it
     * went unanswered) and the re-pin is waiting.
     */
    ANCHOR_LOST,

    /** The mic gave only digital silence while Jarvis counted as foreground, and the one retry didn't help. */
    MIC_SILENCED,
}

/**
 * Process-wide [ModelSetup] and [HandsFreeStatus] for the idle-home setup indicator. Written by [ForegroundWake] (via
 * the hosting service) on the main thread; observed by the UI.
 */
object WakeSetupStatus {
    private val _setup = MutableStateFlow<ModelSetup>(ModelSetup.Idle)
    val setup: StateFlow<ModelSetup> = _setup.asStateFlow()

    private val _handsFree = MutableStateFlow<HandsFreeStatus>(HandsFreeStatus.Ok)
    val handsFree: StateFlow<HandsFreeStatus> = _handsFree.asStateFlow()

    fun set(state: ModelSetup) {
        _setup.value = state
    }

    fun set(status: HandsFreeStatus) {
        _handsFree.value = status
    }
}
