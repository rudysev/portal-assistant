package com.portal.assistant.wake

import android.content.Context
import com.portal.commons.audio.WakeMicConfig
import com.portal.commons.audio.WakeMicEngine
import com.portal.commons.audio.WakeModel
import java.io.File

/**
 * The production [Detector]: the commons [WakeMicEngine] running Vosk on the downloaded model, listening for
 * "hey jarvis". Its wake reaches the [Detector.Listener] on the capture thread, its unavailable report and capture
 * loss on main; [ForegroundWake] hops all three.
 */
class VoskDetector(context: Context, modelDir: File, listener: Detector.Listener) : Detector {
    private val engine = WakeMicEngine(
        context = context,
        config = WakeMicConfig(
            model = WakeModel.Unpacked(modelDir),
            onUnavailable = { listener.onUnavailable() },
            onWake = { listener.onWake() },
            onCaptureLost = listener::onCaptureLost,
        ),
    )

    override fun start() = engine.start()

    override fun pause() = engine.pause()

    override fun close() = engine.close()
}
