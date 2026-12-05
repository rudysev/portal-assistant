package com.portal.commons.audio

import com.portal.commons.audio.ScriptedDecoder.Companion.frame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The wake decoder, tested through [WakeDecoder.create] and its interface. Native libvosk is replaced at the seam by
 * [FakeVoskModel] / [ScriptedDecoder], so grammar building, warm-up, JSON parsing and the matcher run for real. Real
 * `org.json` on the JVM (see `testOptions` in build.gradle.kts).
 */
class WakeDecoderTest {

    private val model = FakeVoskModel()
    private val diagnostics = CopyOnWriteArrayList<String>()

    private var now = 0L

    private fun wakeDecoder(): WakeDecoder? = WakeDecoder.create(model, { diagnostics.add(it) }, clock = { now })

    private fun ready(): WakeDecoder = checkNotNull(wakeDecoder())

    /** Feed one finalizing frame that decodes [json]; returns the wake [WakeDecoder.accept] returned, if any. */
    private fun WakeDecoder.decode(json: String): WakeEvent? {
        model.finals.add(json)
        return accept(frame(3, endpoint = true), FRAME)
    }

    /** Feed one non-finalizing frame at [ms]. */
    private fun WakeDecoder.frameAt(ms: Long, tag: Int = 2) {
        now = ms
        accept(frame(tag), FRAME)
    }

    // ---- final-result decoding → wake / near-miss / flushed final -----------------------------------

    @Test fun confidentWakeIsReturnedWithItsDecode() {
        assertEquals(wake("hey(97) jarvis(99)"), ready().decode(HEY_JARVIS_CONFIDENT))
        assertEquals(emptyList<String>(), diagnostics)
    }

    @Test fun textOnlyDecodeHasNoConfidence_soItDoesNotFire() {
        assertNull(ready().decode("""{"text":"hey jarvis"}"""))
        assertEquals(listOf("near-miss [hey jarvis] rejected: 'hey' under 0.8 floor"), diagnostics)
    }

    @Test fun emptyOrMalformedDecodesReportNothing() {
        val d = ready()
        assertNull(d.decode("""{"text":""}"""))
        assertNull(d.decode("""{"text":"   "}"""))
        assertNull(d.decode("""{"result":[]}"""))
        assertNull(d.decode("""{}"""))
        assertNull(d.decode("not json"))
        assertEquals(emptyList<String>(), diagnostics)
    }

    @Test fun nearMissReportsTheDecodeAndTheGate() {
        val returned = ready().decode(
            """{"result":[{"conf":0.51,"word":"[unk]"},{"conf":0.99,"word":"hey"},{"conf":0.99,"word":"jarvis"}]}""",
        )
        assertNull(returned)
        assertEquals(
            listOf("near-miss [[unk](51) hey(99) jarvis(99)] rejected: contaminated ('[unk]' in decode)"),
            diagnostics,
        )
    }

    @Test fun keywordFreeDecodeIsReportedAsAFlushedFinal() {
        assertNull(ready().decode("""{"result":[{"conf":0.99,"word":"hey"}],"text":"hey"}"""))
        assertEquals(listOf("flushed final [hey(99)]"), diagnostics)
    }

    @Test fun aFrameThatDoesNotFinalizeReportsNothing() {
        assertNull(ready().accept(frame(2), FRAME))
        assertEquals(emptyList<String>(), diagnostics)
    }

    // ---- idle reset: the timer ----------------------------------------------------------------------

    @Test fun keepsBeforeIdleElapses() {
        val d = ready()
        d.frameAt(0)
        d.frameAt(IDLE - 1)
        assertEquals(emptyList<String>(), diagnostics)
    }

    @Test fun resetsAtIdleWhenDecoderQuiet_thenWarmsUpBeforeTheFrame() {
        val d = ready()
        d.frameAt(IDLE, tag = 7)
        assertEquals(listOf(IDLE_RESET), diagnostics)
        assertEquals(warmUp() + "reset" + warmUp() + "frame:7", model.live.log)
    }

    @Test fun captureRestartRestartsTheClock() {
        val d = ready()
        now = 10_000
        d.reset()
        d.frameAt(10_000 + IDLE - 1)
        assertEquals(emptyList<String>(), diagnostics)
        d.frameAt(10_000 + IDLE)
        assertEquals(listOf(IDLE_RESET), diagnostics)
    }

    // ---- idle reset: natural endpoints keep pushing it back -----------------------------------------

    @Test fun naturalEndpointsKeepDeferringTheReset() {
        val d = ready()
        // A quiet room endpoints every ~5 s; each one restarts the clock, so the reset never becomes due no
        // matter how long capture runs (100 s here, well past the force cap).
        repeat(20) {
            now += 5_000
            d.accept(frame(3, endpoint = true), FRAME)
        }
        assertEquals(emptyList<String>(), diagnostics)
        // Endpoints stop (continuous non-endpointing audio) → due IDLE after the last one.
        val lastEndpoint = now
        d.frameAt(lastEndpoint + IDLE - 1)
        assertEquals(emptyList<String>(), diagnostics)
        d.frameAt(lastEndpoint + IDLE)
        assertEquals(listOf(IDLE_RESET), diagnostics)
    }

    // ---- idle reset: never mid-utterance (until the backstop) ---------------------------------------

    @Test fun defersWhileAnyPartialIsInFlight() {
        val d = ready()
        model.live.partial = """{"partial" : "hey jar"}"""
        d.frameAt(IDLE)
        // A bare "[unk]" partial still counts — a real "hey" may still be settling.
        model.live.partial = """{"partial" : "[unk]"}"""
        d.frameAt(IDLE + 1)
        assertEquals(emptyList<String>(), diagnostics)
    }

    @Test fun quietEmptyOrUnreadablePartialsDoNotDefer() {
        val d = ready()
        val quiet = listOf("""{"partial" : ""}""", """{"partial" : "   "}""", """{}""", "not json")
        quiet.forEach {
            model.live.partial = it
            d.frameAt(now + IDLE)
        }
        assertEquals(List(quiet.size) { IDLE_RESET }, diagnostics)
    }

    @Test fun deferredResetFiresAtTheNextQuietMoment() {
        val d = ready()
        model.live.partial = """{"partial" : "hey jar"}"""
        d.frameAt(IDLE) // "hey jar…" in flight — hold
        assertEquals(emptyList<String>(), diagnostics)
        model.live.partial = """{"partial" : ""}"""
        d.frameAt(IDLE + 900) // utterance over — reset now
        assertEquals(listOf(IDLE_RESET), diagnostics)
    }

    @Test fun forcesResetPastBackstopEvenMidUtterance() {
        val d = ready()
        model.live.partial = """{"partial" : "hey jar"}"""
        d.frameAt(FORCE - 1)
        assertEquals(emptyList<String>(), diagnostics)
        d.frameAt(FORCE)
        assertEquals(listOf(FORCED_RESET), diagnostics)
    }

    @Test fun quietResetPastBackstopIsAnOrdinaryReset() {
        // "forced mid-decode" means "clipped speech is possible" in the log — a quiet late reset isn't that.
        ready().frameAt(FORCE + 1)
        assertEquals(listOf(IDLE_RESET), diagnostics)
    }

    @Test fun clockRestartsAfterQuietReset() {
        val d = ready()
        d.frameAt(IDLE)
        d.frameAt(IDLE + IDLE - 1)
        assertEquals(listOf(IDLE_RESET), diagnostics)
        d.frameAt(IDLE + IDLE)
        assertEquals(listOf(IDLE_RESET, IDLE_RESET), diagnostics)
    }

    @Test fun clockRestartsAfterForcedReset() {
        val d = ready()
        model.live.partial = """{"partial" : "hey jar"}"""
        d.frameAt(FORCE)
        d.frameAt(FORCE + IDLE - 1)
        d.frameAt(FORCE + IDLE) // deferred again, not forced
        assertEquals(listOf(FORCED_RESET), diagnostics)
        d.frameAt(FORCE + FORCE)
        assertEquals(listOf(FORCED_RESET, FORCED_RESET), diagnostics)
    }

    @Test fun partialIsQueriedOnlyOnceTheResetIsDue() {
        // The partial is a native call; it must not be made on every frame.
        val d = ready()
        d.frameAt(0)
        d.frameAt(IDLE - 1)
        assertEquals(0, model.live.partialQueries)
        d.frameAt(IDLE)
        assertEquals(1, model.live.partialQueries)
    }

    // ---- grammar ------------------------------------------------------------------------------------

    @Test fun grammarListsThePhraseTheLeadAndTheDecoysThenUnk_butNoBareKeyword() {
        ready()
        val entries = listOf("hey jarvis", "hey") + WakeMatcher.DECOYS + "[unk]"
        assertEquals(entries.joinToString(prefix = "[", postfix = "]") { "\"$it\"" }, model.decoders.single().grammar)
    }

    @Test fun rejectedGrammarFallsBackToOpenVocabulary() {
        model.rejectGrammar = true
        val d = ready()
        assertNull(model.decoders.single().grammar)
        // the matcher still runs over the open-vocabulary decode
        assertEquals(wake("hey(97) jarvis(99)"), d.decode(HEY_JARVIS_CONFIDENT))
    }

    // ---- warm-up ------------------------------------------------------------------------------------

    @Test fun theFirstDecoderIsWarmedWithTenSilentFrames() {
        ready().accept(frame(2), FRAME)
        assertEquals(warmUp() + "frame:2", model.live.log)
    }

    @Test fun resetRewarmsBeforeTheNextFrame() {
        val d = ready()
        d.accept(frame(2), FRAME)
        d.reset()
        d.accept(frame(3), FRAME)
        assertEquals(warmUp() + "frame:2" + "reset" + warmUp() + "frame:3", model.live.log)
    }

    // ---- create / close -----------------------------------------------------------------------------

    @Test fun failedFirstBuildIsNullAndClosesTheModel() {
        model.failBuilds = true
        assertNull(wakeDecoder())
        assertTrue(model.decoders.isEmpty())
        assertEquals(1, model.closeCount)
    }

    @Test fun closeFreesTheDecoderAndTheModel() {
        ready().close()
        assertTrue(model.live.closed)
        assertEquals(1, model.closeCount)
    }

    private fun wake(transcript: String) = WakeEvent(transcript)

    private fun warmUp() = List(WakeDecoder.WARMUP_SILENCE_FRAMES) { "silence" }

    private companion object {
        const val IDLE = 25_000L
        const val FORCE = 60_000L
        const val IDLE_RESET = "idle reset (bounding Vosk lattice)"
        const val FORCED_RESET = "idle reset forced mid-decode (bounding Vosk lattice)"
    }
}
