package com.portal.commons.audio

import com.portal.commons.audio.WakeMatcher.RecWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Accuracy policy tests — the heart of "fire on a real wake, don't miss one, don't false-trigger".
 * [WakeMatcher] is a pure function, so every precision/recall trade-off for "hey jarvis" is pinned down here.
 */
class WakeMatcherTest {

    private fun rec(vararg pairs: Pair<String, Double>) = pairs.map { RecWord(it.first, it.second) }

    private fun match(vararg pairs: Pair<String, Double>) = WakeMatcher.match(rec(*pairs))

    private fun evaluate(vararg pairs: Pair<String, Double>) = WakeMatcher.evaluate(rec(*pairs))

    // ---- recall: don't miss a genuine wake ---------------------------------------------------------

    @Test fun cleanPhrase_highConfidence_matches() {
        assertTrue(match("hey" to 0.99, "jarvis" to 0.98))
    }

    @Test fun heyVariants_areAccepted() {
        for (hey in listOf("hey", "hay")) {
            assertTrue("matched on '$hey'", match(hey to 0.9, "jarvis" to 0.99))
        }
    }

    @Test fun caseInsensitive() {
        assertTrue(match("HEY" to 0.9, "Jarvis" to 0.99))
    }

    @Test fun cleanThreeWordPhrase_stillMatches() {
        // Guard against over-blocking: a real wake with a stray lead-in word (3 words, keyword over floor) fires.
        assertTrue(match("um" to 0.5, "hey" to 0.9, "jarvis" to 0.99))
    }

    @Test fun confidentHey_matches() {
        // A genuine bare wake — no "[unk]", confident "hey" (≥ LEAD_MIN_CONF), keyword over floor — must fire.
        assertTrue(match("hey" to 0.96, "jarvis" to 0.95))
    }

    // ---- precision: don't fire on non-wakes --------------------------------------------------------

    @Test fun looseHeyWords_areRejected() {
        // "a", "hi", and "he" were too loose a lead-in (common filler / mis-decodes), so they don't count as "hey".
        for (notHey in listOf("a", "hi", "he")) {
            assertFalse("fired on '$notHey'", match(notHey to 0.9, "jarvis" to 0.99))
        }
    }

    @Test fun keywordWithoutHey_doesNotMatch() {
        assertFalse(match("jarvis" to 0.99))
        assertFalse(match("tell" to 0.9, "jarvis" to 0.99))
    }

    @Test fun lookAlikeWord_doesNotMatch() {
        assertFalse(match("hey" to 0.9, "jeremy" to 0.9))
    }

    @Test fun emptyInput_doesNotMatch() {
        assertFalse(WakeMatcher.match(emptyList()))
    }

    @Test fun cleanPhraseButLowConfidence_doesNotMatch() {
        // A clean phrase alone is not enough: the keyword must clear its floor.
        assertFalse(match("hey" to 0.9, "jarvis" to 0.40))
    }

    @Test fun noPerWordConfidence_doesNotMatch() {
        // conf == -1 (the Decoder gave no score) can't clear a floor.
        assertFalse(match("hey" to -1.0, "jarvis" to -1.0))
    }

    @Test fun longBackgroundDecode_doesNotMatch() {
        // The observed live-stream FP shape: a 6-word decode with "hey jarvis" at the tail. Not a clean phrase.
        assertFalse(match("foo" to 1.0, "bar" to 0.98, "baz" to 0.99, "qux" to 0.9, "hey" to 0.99, "jarvis" to 0.99))
    }

    @Test fun keywordMentionedEarlier_thenWake_isStillTooLong() {
        // "did you ask jarvis? … oh wait, hey jarvis": the last "jarvis" has its "hey", but the decode is no clean
        // phrase, so it doesn't fire.
        val out = evaluate(
            "did" to 0.9,
            "you" to 0.9,
            "ask" to 0.9,
            "jarvis" to 0.9,
            "oh" to 0.9,
            "wait" to 0.9,
            "hey" to 0.99,
            "jarvis" to 0.99,
        )
        assertTrue(out is WakeMatcher.Outcome.NearMiss && "phrase too long" in out.reason)
    }

    @Test fun embeddedHighConfidence_doesNotMatch() {
        // The accepted trade-off, pinned: an embedded wake (5 words) does NOT fire even at 0.99.
        assertFalse(match("hey" to 0.9, "could" to 0.8, "you" to 0.8, "ask" to 0.8, "jarvis" to 0.99))
    }

    @Test fun exactProductionFalseFire_doesNotMatch() {
        // The real live-stream FP verbatim: a 6-word [unk]-laden decode carrying "alexa" and "hey jarvis".
        assertFalse(
            match("[unk]" to 1.0, "alexa" to 0.79, "[unk]" to 0.98, "[unk]" to 0.99, "hey" to 0.84, "jarvis" to 0.83),
        )
    }

    @Test fun weakHey_doesNotMatch() {
        // A short clean "hey jarvis", jarvis over its floor but "hey" under-confident at 0.66 — the signature of
        // background audio, observed live during a phone call. (No "[unk]", so contamination isn't what's tested.)
        assertFalse(match("hey" to 0.66, "jarvis" to 0.99))
    }

    @Test fun borderlineHey_doesNotMatch() {
        // A live false wake: no "hey" was spoken, but room audio just before a bare "jarvis" decoded as
        // `hey(71) jarvis(99)`. Replayed offline it fires only while the floor is 0.70, so a 0.7x "hey" is rejected.
        assertFalse(match("hey" to 0.71, "jarvis" to 0.99))
    }

    @Test fun decoyInDecode_doesNotMatch() {
        // A decoy is a named "[unk]": speech the grammar explains as "harvey" rather than "jarvis" is still
        // non-wake audio in the window, so it is rejected just as "[unk]" is.
        assertEquals(
            WakeMatcher.Outcome.NearMiss("contaminated ('harvey' in decode)"),
            evaluate("harvey" to 0.80, "hey" to 0.99, "jarvis" to 0.99),
        )
    }

    @Test fun decoys_noneOfThemALeadOrTheKeyword() {
        assertTrue(WakeMatcher.DECOYS.isNotEmpty())
        assertTrue(WakeMatcher.DECOYS.none { it == WakeMatcher.KEYWORD || it in WakeMatcher.LEADS })
    }

    @Test fun contaminatedDecode_doesNotMatch() {
        // The live FP verbatim: `[unk](51) hey(99) jarvis(99)` — a 3-word "clean" phrase with BOTH words maxed,
        // so no confidence floor could ever catch it. A genuine close-mic wake never decodes an "[unk]".
        assertFalse(match("[unk]" to 0.51, "hey" to 0.99, "jarvis" to 0.99))
    }

    // ---- evaluate(): near-miss diagnostics ---------------------------------------------------------
    // The keyword decoded but a gate rejected it → NearMiss carrying the failing gate's reason.

    @Test fun evaluate_match_mirrorsMatch() {
        assertEquals(WakeMatcher.Outcome.Match, evaluate("hey" to 0.99, "jarvis" to 0.99))
    }

    @Test fun evaluate_noKeyword_isNone() {
        // Ambient speech with no "jarvis" isn't worth logging.
        assertEquals(WakeMatcher.Outcome.None, evaluate("hello" to 0.9, "there" to 0.9))
        assertEquals(WakeMatcher.Outcome.None, WakeMatcher.evaluate(emptyList()))
    }

    @Test fun evaluate_keywordWithoutHey_isNearMiss() {
        val out = evaluate("tell" to 0.9, "jarvis" to 0.99)
        assertTrue(out is WakeMatcher.Outcome.NearMiss && "no 'hey'" in out.reason)
    }

    @Test fun evaluate_weakHey_isNearMiss() {
        val out = evaluate("hey" to 0.66, "jarvis" to 0.99)
        assertTrue(out is WakeMatcher.Outcome.NearMiss && "'hey' under" in out.reason)
    }

    @Test fun evaluate_lowKeywordConf_isNearMiss() {
        val out = evaluate("hey" to 0.9, "jarvis" to 0.40)
        assertTrue(out is WakeMatcher.Outcome.NearMiss && "'jarvis'" in out.reason && "floor" in out.reason)
    }

    @Test fun evaluate_longPhrase_isNearMiss() {
        // Four real words, no "[unk]", so the length gate (not the contamination gate) is what fires.
        val out = evaluate("um" to 0.5, "hey" to 0.96, "jarvis" to 0.99, "weather" to 0.9)
        assertTrue(out is WakeMatcher.Outcome.NearMiss && "phrase too long" in out.reason)
    }

    @Test fun evaluate_contaminated_isNearMiss() {
        val out = evaluate("[unk]" to 0.51, "hey" to 0.99, "jarvis" to 0.99)
        assertTrue(out is WakeMatcher.Outcome.NearMiss && "contaminated" in out.reason)
    }

    // ---- doubled-lead recall: Vosk splits one spoken "hey" into repeats (collapseRepeats) -------------

    @Test fun collapseRepeats_foldsConsecutiveDuplicates_keepingMaxConf() {
        val out = WakeMatcher.collapseRepeats(rec("hey" to 0.72, "hey" to 0.98, "hey" to 1.0, "jarvis" to 1.0))
        assertEquals(listOf(RecWord("hey", 1.0), RecWord("jarvis", 1.0)), out)
    }

    @Test fun collapseRepeats_keepsDistinctAndNonAdjacent() {
        // distinct words untouched; non-adjacent repeats are NOT merged (conservative).
        val out = WakeMatcher.collapseRepeats(rec("hey" to 0.9, "jarvis" to 0.9, "hey" to 0.8, "jarvis" to 0.8))
        assertEquals(4, out.size)
    }

    @Test fun doubledHey_matches() {
        // `[hey hey hey jarvis]` for one spoken "hey jarvis" (Vosk split the lead) → folds to a clean
        // 2-word phrase → fires. Without the fold this was rejected as "phrase too long" (missed on-device).
        assertTrue(match("hey" to 0.72, "hey" to 0.98, "hey" to 1.0, "jarvis" to 1.0))
    }

    @Test fun doubledKeyword_matches() {
        // `[hey jarvis jarvis jarvis]` folds the repeated keyword → clean phrase → fires.
        assertTrue(match("hey" to 0.99, "jarvis" to 0.9, "jarvis" to 1.0, "jarvis" to 0.95))
    }

    @Test fun repeatedLead_doesNotDefeatContaminationGate() {
        // Folding repeats must NOT fold "[unk]" away — a contaminated decode with a doubled hey is still rejected.
        val out = evaluate("[unk]" to 0.5, "hey" to 0.99, "hey" to 1.0, "jarvis" to 0.99)
        assertTrue(out is WakeMatcher.Outcome.NearMiss && "contaminated" in out.reason)
    }

    @Test fun distinctFillerWords_stillTooLong_afterCollapse() {
        // Only *adjacent duplicates* fold; genuine multi-word fillers still exceed the clean-phrase limit.
        val out = evaluate("hey" to 0.96, "could" to 0.8, "you" to 0.8, "jarvis" to 0.99)
        assertTrue(out is WakeMatcher.Outcome.NearMiss && "phrase too long" in out.reason)
    }

    @Test fun doubledUnk_foldsToOne_contaminationStillFires() {
        // Folding a repeated "[unk]" must keep one "[unk]" — it must never launder contamination away.
        val out = evaluate("[unk]" to 0.9, "[unk]" to 0.5, "hey" to 0.99, "jarvis" to 0.99)
        assertTrue(out is WakeMatcher.Outcome.NearMiss && "contaminated" in out.reason)
    }
}
