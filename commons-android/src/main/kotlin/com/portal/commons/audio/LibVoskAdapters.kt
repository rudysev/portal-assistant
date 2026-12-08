package com.portal.commons.audio

import com.portal.commons.PcmCaptureFormat
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File

/**
 * The libvosk [VoskModelLoader]: loads the model the app downloaded at runtime and unpacked into [dir], straight from
 * disk on a background thread (the native load is heavy). A dir that isn't a complete model fails.
 */
internal class LibVoskModelLoader(private val dir: File) : VoskModelLoader {

    override fun load(onLoaded: (VoskModel) -> Unit, onFailed: () -> Unit) {
        // A complete Vosk model has all of [MODEL_DIRS]; a partial dir (e.g. a truncated download) fails fast
        // here instead of after a slow native Model() load — defense in depth for any unpacked model.
        if (MODEL_DIRS.any { !File(dir, it).isDirectory }) {
            onFailed()
            return
        }
        Thread {
            val m = runCatching { Model(dir.absolutePath) }.getOrNull()
            if (m != null) onLoaded(LibVoskModel(m)) else onFailed()
        }.apply {
            isDaemon = true
            name = "wake-model-load"
        }.start()
    }

    private companion object {
        val MODEL_DIRS = listOf("am", "conf", "graph", "ivector") // every dir a complete Vosk model has
    }
}

/** The libvosk [VoskModel]: a pass-through over [Model]. */
internal class LibVoskModel(private val model: Model) : VoskModel {

    override fun newDecoder(grammar: String?): VoskDecoder {
        val rate = PcmCaptureFormat.SAMPLE_RATE.toFloat()
        val rec = if (grammar != null) Recognizer(model, rate, grammar) else Recognizer(model, rate)
        runCatching { rec.setWords(true) } // per-word confidence, which the matcher gates on
        return LibVoskDecoder(rec)
    }

    override fun close() = model.close()
}

/** The libvosk [VoskDecoder]: a pass-through over [Recognizer]. */
internal class LibVoskDecoder(private val rec: Recognizer) : VoskDecoder {
    override fun acceptFrame(buf: ByteArray, n: Int): Boolean = rec.acceptWaveForm(buf, n)

    override fun finalResult(): String = rec.result

    override fun partialResult(): String = rec.partialResult

    override fun reset() = rec.reset()

    override fun close() = rec.close()
}
