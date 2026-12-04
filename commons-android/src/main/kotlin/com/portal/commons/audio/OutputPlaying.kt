package com.portal.commons.audio

import android.content.Context
import android.media.AudioManager

/**
 * Whether the device plays audio on the media stream right now (an assistant's replies and previews, music apps):
 * the [com.portal.commons.CapturePolicy.Silence.outputPlaying] a capture passes so the zeros of Portal gen2's echo
 * gate (the HAL zeroes every input source while the speaker plays loud) don't count as a silenced capture.
 * `USAGE_ASSISTANT` and `USAGE_MEDIA` both play on that stream. Checked on gen2: once it turns false, the gate's
 * zeros last at most ~120 ms more.
 */
fun outputPlaying(context: Context): () -> Boolean {
    val audio = context.applicationContext.getSystemService(AudioManager::class.java)
    return { audio?.isMusicActive == true }
}
