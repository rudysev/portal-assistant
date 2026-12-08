package com.portal.commons.audio

/**
 * A "hey jarvis" matched by the wake detector and delivered to the [WakeMicEngine] consumer. [transcript] is a
 * human-readable decode for the log.
 */
data class WakeEvent(val transcript: String)
