package com.portal.assistant

/**
 * How the PiP anchor enters picture-in-picture.
 *
 * The Portal+ gen1 firmware (Android 9) hides `android.software.picture_in_picture` from third-party apps
 * (`hasSystemFeature` says false in the app while `pm list features` lists it), and Android 9's
 * `Activity.enterPictureInPictureMode` checks that feature in the app's own process and returns false without asking
 * the system. The system itself supports PiP. So when the public API refuses, the anchor makes the same call
 * straight to the activity manager ([systemCall]), which pins it. Measured on a gen1, Dec 2026.
 */
internal object PipEntry {

    enum class Outcome { Pinned, PinnedBySystemCall, Refused }

    /** Try [publicApi], then [systemCall]; a throwing call counts as a refusal and is passed to [onFailure]. */
    fun enter(publicApi: () -> Boolean, systemCall: () -> Boolean, onFailure: (Throwable) -> Unit = {}): Outcome {
        fun tried(call: () -> Boolean) = runCatching(call).onFailure(onFailure).getOrDefault(false)
        return when {
            tried(publicApi) -> Outcome.Pinned
            tried(systemCall) -> Outcome.PinnedBySystemCall
            else -> Outcome.Refused
        }
    }
}
