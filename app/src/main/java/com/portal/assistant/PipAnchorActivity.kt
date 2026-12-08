package com.portal.assistant

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import com.portal.assistant.service.AssistantService
import com.portal.assistant.ui.Orb
import com.portal.assistant.ui.theme.AssistantTheme
import com.portal.commons.DebugLog
import java.lang.ref.WeakReference

/**
 * The **PiP anchor**: a small picture-in-picture window that keeps Jarvis counted as foreground by the Portal's audio
 * policy (an app with no visible activity gets a silenced mic), so "hey jarvis" and the conversation it starts hear
 * real audio with another app in front. Its own task, excluded from recents (see the manifest); it enters PiP as soon
 * as it resumes and shows a small Orb at rest in its bottom-right corner, on a transparent background, with no
 * controls of its own.
 *
 * Size and corner are the system's: a 16:9 aspect ratio gets the default PiP size, the smallest a Portal+ gives
 * (about 440×250 px on its 1920×1080, 160 dpi screen), at the default bottom-right gravity. Neither can be set by an
 * app on API 28/29.
 *
 * It decides nothing: it reports its visibility (started ↔ stopped) to [AssistantService], which forwards it to
 * Foreground wake, and Foreground wake decides when to ask for it ([pin]). Expanding it from the PiP menu opens the
 * main screen; closing it from the PiP menu finishes it, which Foreground wake sees as the anchor stopping being
 * visible.
 */
class PipAnchorActivity : ComponentActivity() {

    private var enteredPip = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = WeakReference(this)
        setContent {
            AssistantTheme {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.BottomEnd) {
                    Orb(Modifier.size(ORB_SIZE)) // at rest
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        AssistantService.onAnchorVisibility(this, visible = true)
    }

    override fun onResume() {
        super.onResume()
        if (!enteredPip) enterPip()
    }

    override fun onStop() {
        super.onStop()
        AssistantService.onAnchorVisibility(this, visible = false)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (current?.get() === this) current = null
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        // Finishing (unpinned, or already decided below) is neither an expand nor a dismiss.
        if (isInPictureInPictureMode || isFinishing) return
        // Leaving PiP: still started means the user expanded it (open the main screen in its own task); already
        // stopped means it was closed from the PiP menu. Either way the anchor goes, and Foreground wake hears it.
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            DebugLog.log("PiP anchor expanded → main screen")
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            DebugLog.log("PiP anchor dismissed")
        }
        finish()
    }

    private fun enterPip() {
        val params = PictureInPictureParams.Builder().setAspectRatio(Rational(ASPECT_WIDTH, ASPECT_HEIGHT)).build()
        // The public API refuses on a gen1 (see PipEntry); then ask the activity manager directly. If both fail
        // there's no anchor, and the activity must not sit full screen over the user's app.
        val outcome = PipEntry.enter(
            publicApi = { enterPictureInPictureMode(params) },
            systemCall = { enterPipBySystemCall(params) },
            onFailure = { DebugLog.log("PiP anchor couldn't enter picture-in-picture: ${it.message}") },
        )
        enteredPip = outcome != PipEntry.Outcome.Refused
        when (outcome) {
            PipEntry.Outcome.Pinned -> DebugLog.log("PiP anchor pinned")

            PipEntry.Outcome.PinnedBySystemCall -> DebugLog.log("PiP anchor pinned (system call)")

            PipEntry.Outcome.Refused -> {
                DebugLog.log("PiP anchor refused picture-in-picture")
                finish()
            }
        }
    }

    /**
     * `enterPictureInPictureMode(token, params)` on the activity manager (API 28) or activity task manager (API 29+),
     * the call `Activity.enterPictureInPictureMode` makes once its in-process feature check passes. Reflection: it's
     * hidden API, deliberately: it's the only way in while the firmware hides the PiP feature (see [PipEntry]), and a
     * failure here only means no anchor, which Foreground wake already reports.
     */
    @SuppressLint("DiscouragedPrivateApi", "PrivateApi")
    private fun enterPipBySystemCall(params: PictureInPictureParams): Boolean {
        val token = Activity::class.java.getDeclaredField("mToken").apply { isAccessible = true }.get(this)
        val managerClass = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Class.forName("android.app.ActivityTaskManager")
        } else {
            ActivityManager::class.java
        }
        val manager = managerClass.getMethod("getService").invoke(null)
        return manager.javaClass
            .getMethod("enterPictureInPictureMode", IBinder::class.java, PictureInPictureParams::class.java)
            .invoke(manager, token, params) as Boolean
    }

    companion object {
        // 16:9 — the Portal's own screen shape, which gets the system's default (smallest) PiP size.
        private const val ASPECT_WIDTH = 16
        private const val ASPECT_HEIGHT = 9

        // The Orb's draw area: its core is about half of it (≈60 px on a gen1's 160 dpi screen), half the window's
        // height, so the anchor stays a small dot in the corner. The window itself can't be made smaller.
        private val ORB_SIZE = 116.dp

        // The live anchor, for [unpin]. Weak so a finished anchor is never kept; main thread only.
        private var current: WeakReference<PipAnchorActivity>? = null

        /**
         * Remove the anchor (hands-free turned off): finish it if it's there. Its `onStop` reports it hidden, as a
         * dismiss would. Main thread only.
         */
        fun unpin() {
            val anchor = current?.get() ?: return
            DebugLog.log("PiP anchor unpinned (hands-free off)")
            anchor.finish()
        }

        /** Pin the anchor: start it in its own task; it enters PiP itself. Call only while it isn't visible. */
        fun pin(context: Context) {
            context.startActivity(
                Intent(context, PipAnchorActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}
