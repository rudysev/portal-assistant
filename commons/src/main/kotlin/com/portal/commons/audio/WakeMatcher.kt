package com.portal.commons.audio

/**
 * The wake-trigger **decision** for the one wake word, "hey jarvis", as a pure function — no Vosk, no Android, no
 * I/O — so it is fully unit-testable and the accuracy policy lives in one obvious place.
 *
 * A wake fires only on a **clean, uncontaminated phrase**: **no `[unk]`** ([UNK_TOKEN]) and no decoy ([DECOYS]),
 * ≤ [CLEAN_PHRASE_MAX_WORDS] words, a **confident** preceding [LEAD] (≥ [LEAD_MIN_CONF]) and the [KEYWORD] over
 * [KEYWORD_MIN_CONF]. The mandatory lead is the first guard (a bare keyword, look-alike, or noise-decoded keyword never
 * fires), but for a soundalike-prone keyword it is **not sufficient** that one is merely *present*: background audio
 * (TV/music, or a phone call on a speaker) can decode a full "hey jarvis" — inside a long `[unk]`-laden final
 * (observed: `[unk] alexa [unk] [unk] hey jarvis`, jarvis at 0.83), as a short contaminated phrase (observed live:
 * `[unk] hey jarvis`, both words at ~0.99 — *every* confidence floor cleared), or with a *weak* "hey" (during a phone
 * call nearby: `[unk] hey jarvis`, hey at 0.66). The **no-`[unk]`** gate blocks the first two — a genuine close-mic
 * wake decodes as a bare "hey jarvis" with no `[unk]`, so it costs no recall and catches what no confidence floor can;
 * the [LEAD_MIN_CONF] floor blocks the weak-lead case. **Trade-off:** an embedded wake ("hey could you ask jarvis") or
 * one Vosk pads with an `[unk]` does *not* fire — rare, and not worth the false fires.
 */
object WakeMatcher {

    /** The salient word the matcher spots. */
    const val KEYWORD = "jarvis"

    /** The word that must precede [KEYWORD]. */
    const val LEAD = "hey"

    /** The wake phrase, as the wake decoder's grammar offers it. */
    const val PHRASE = "$LEAD $KEYWORD"

    /**
     * The confidence [KEYWORD] must clear. Genuine wakes on the Portal decode jarvis at 0.98 or above (208 of 211
     * logged); speakerphone speech across the room decoded a clean "hey jarvis" with jarvis at 0.90, which this
     * rejects.
     */
    const val KEYWORD_MIN_CONF = 0.95

    /** Utterances this short (in words) count as a "clean phrase". */
    const val CLEAN_PHRASE_MAX_WORDS = 3

    /**
     * Confidence floor the preceding lead must clear. It blocks a background-audio FP that assembles a short clean
     * "hey jarvis" with an under-confident "hey" — observed live at 0.66 during a phone call held near the Portal, and
     * room audio before a bare "jarvis" decoded as `hey(71)`. A quiet, unstressed "hey" in a genuine wake can decode
     * at 0.7x too, so 0.70 caught more wakes, but it let that second false wake through, so the floor is back at
     * 0.80.
     */
    const val LEAD_MIN_CONF = 0.80

    /**
     * Decoded words accepted as the [LEAD] (open recognition mishears it): "hey" tolerates "hay" (Vosk's frequent
     * mishearing); `a`, `hi`, and `he` were deliberately *not* added as too-common lead-ins that widened false fires.
     */
    val LEADS: Set<String> = setOf("hey", "hay")

    /**
     * **Decoys**: words that sound like [KEYWORD], added to the wake decoder's grammar so ordinary speech has a closer
     * match than the keyword. With only the phrase, the lead and "[unk]" to choose from, the decoder forces speech
     * like "this is" or "his job" onto "jarvis" (at confidences up to 1.00), dozens of times an hour of talk; each is
     * one stray "hey" away from a false wake. Replaying 19 minutes of a talk that false-fired near the Portal,
     * these took "jarvis" decodes from 16 to 1, and the recorded wakes still fired.
     *
     * A decoy in the decode is contamination, like [UNK_TOKEN]. Never a lead or the keyword, and no common short
     * words: the decoder fits those to the lead-in before a real "hey jarvis" (`the hey jarvis`), which costs the wake.
     */
    val DECOYS: List<String> = listOf(
        "travis", "davis", "harvest", "nervous", "service", "jars", "java", "jealous", "garage", "marvin",
        "purpose", "carvings", "chavez", "harvey", "charges", "arches",
    )

    private val DECOY_SET: Set<String> = DECOYS.toSet()

    /**
     * Vosk's "unknown" escape token — the single source of truth for it: the wake decoder's grammar adds
     * this exact string to the grammar and this gate rejects it, so the two can't drift. Its presence in a
     * final decode means non-wake audio was captured in the same window — contamination, since a genuine
     * close-mic wake never decodes one.
     */
    const val UNK_TOKEN = "[unk]"

    private const val PERCENT = 100 // a 0..1 confidence renders as a whole percent

    /** One recognized word and its confidence (−1 when the Decoder gave no per-word score). */
    data class RecWord(val word: String, val conf: Double)

    /**
     * Outcome of evaluating a decode — a [Match], a [NearMiss] ([KEYWORD] decoded but a gate rejected it, carried
     * with the failing gate's reason for the diagnostic log), or [None] (nothing wake-like, so not worth logging).
     */
    sealed interface Outcome {
        data object Match : Outcome
        data class NearMiss(val reason: String) : Outcome
        data object None : Outcome
    }

    /**
     * Collapse runs of the same consecutive word into a single token (keeping the run's highest
     * confidence), so a repeated **lead or keyword** counts once against the clean-phrase length gate.
     *
     * Vosk sometimes emits one spoken word as several identical tokens — observed on human speech as
     * `[hey hey jarvis]` (and `[hey hey hey jarvis]`) for a single "hey jarvis", where the extra "hey"s are
     * the same sound segmented across a tight (< ~250 ms) intra-utterance boundary, not a second word.
     * Left as-is they push a genuine wake over [CLEAN_PHRASE_MAX_WORDS] and it is rejected as "phrase too
     * long" (a missed wake, confirmed on-device). Collapsing is mechanism-agnostic: a stutter, an acoustic
     * segmentation, or a quick repeat all fold to one.
     *
     * Only **adjacent identical** words merge, so nothing a gate relies on is lost: distinct words still
     * count in full (an embedded "hey could you ask jarvis" stays long → still rejected), and "[unk]" — the
     * contamination marker — is a distinct word that never folds into a keyword/lead (a doubled "[unk]"
     * folds to *one* "[unk]", so contamination still fires).
     * Non-adjacent repeats ("hey jarvis hey jarvis") are left as-is.
     *
     * The fold is **word-agnostic** (any adjacent duplicate, not only a lead/keyword): a doubled *filler*
     * like "um um hey jarvis" also collapses, which can shorten a borderline phrase. Accepted trade-off —
     * Vosk duplicates the lead far more than fillers, and a match still requires the lead + keyword within
     * [CLEAN_PHRASE_MAX_WORDS] and no [UNK_TOKEN]. Narrow to lead/keyword tokens only if filler-doubling
     * ever surfaces in the near-miss logs.
     *
     * Expects already-lowercased input (as [evaluate] passes). Pure + static, so it is unit-tested.
     */
    fun collapseRepeats(words: List<RecWord>): List<RecWord> {
        if (words.size < 2) return words
        val out = ArrayList<RecWord>(words.size)
        for (rw in words) {
            val last = out.lastOrNull()
            if (last != null && last.word == rw.word) {
                // Same sound decoded twice in a row — keep the higher-confidence instance, drop the duplicate.
                if (rw.conf > last.conf) out[out.size - 1] = rw
            } else {
                out.add(rw)
            }
        }
        return out
    }

    /** Whether "hey jarvis" was genuinely spoken in [words]. Deterministic and side-effect-free. */
    fun match(words: List<RecWord>): Boolean = evaluate(words) == Outcome.Match

    /**
     * Like [match] but also reports *why* a decode that carried [KEYWORD] was rejected, so the mic owner can log
     * near-misses for tuning.
     */
    fun evaluate(words: List<RecWord>): Outcome {
        // Fold consecutive duplicate tokens (Vosk can split one spoken "hey" into several) BEFORE the gates,
        // so a repeated lead doesn't trip the clean-phrase length limit — see [collapseRepeats].
        val lower = collapseRepeats(words.map { RecWord(it.word.lowercase(), it.conf) })
        // Use the LAST occurrence of the keyword so a tail "hey jarvis" still has a preceding "hey" to find.
        val i = lower.indexOfLast { it.word == KEYWORD }
        if (i < 0) return Outcome.None
        return rejectionReason(lower, i)?.let(Outcome::NearMiss) ?: Outcome.Match
    }

    /**
     * The gates for the keyword at index [i], in order: demand the lead, an UNCONTAMINATED, CLEAN phrase, a CONFIDENT
     * lead and the keyword over its floor — see the class KDoc for why mere lead *presence* isn't enough. Null if the
     * wake fires, else a human-readable reason for the rejection.
     */
    private fun rejectionReason(lower: List<RecWord>, i: Int): String? {
        val before = lower.subList(0, i)
        // A decoy is a named "[unk]": non-wake speech, only explained by a closer word.
        val contaminant = lower.firstOrNull { it.word == UNK_TOKEN || it.word in DECOY_SET }?.word
        return when {
            before.none { it.word in LEADS } -> "no '$LEAD' before '$KEYWORD'"

            // An "[unk]" in the final means non-wake audio decoded in the same window. A genuine close-mic wake
            // decodes as a bare "hey jarvis" with no "[unk]" (observed across every real fire); a leading/trailing
            // "[unk]" is the tell-tale of background audio assembling a wake (observed live FP:
            // `[unk](51) hey(99) jarvis(99)` — both words maxed, so no confidence floor could catch it).
            contaminant != null -> "contaminated ('$contaminant' in decode)"

            lower.size > CLEAN_PHRASE_MAX_WORDS -> "phrase too long (${lower.size} words > $CLEAN_PHRASE_MAX_WORDS)"

            before.none { it.word in LEADS && it.conf >= LEAD_MIN_CONF } -> "'$LEAD' under $LEAD_MIN_CONF floor"

            lower[i].conf < KEYWORD_MIN_CONF -> "'$KEYWORD' ${conf(lower[i].conf)} under $KEYWORD_MIN_CONF floor"

            else -> null
        }
    }

    /** Render a confidence for a log reason (`conf%`, or `?` when the Decoder gave no score). */
    private fun conf(c: Double): String = if (c < 0) "?" else "${(c * PERCENT).toInt()}%"
}
