package com.portal.assistant.conversation

/**
 * The conversation as a **pure state machine** — `reduce(state, event) -> (state, actions)` with no
 * Android, no I/O, no threads — so the tricky event orderings are exhaustively unit-testable (the same
 * pattern as `:commons`' `WakeMatcher`). The impure [AssistantEngine] runs this
 * on one Handler thread: every callback (backend, PcmPlayer, timers) becomes an [Event] posted to
 * that thread, so there are no locks and no races — which is what lets us delete the reference app's
 * CAS latch.
 *
 * Phases: [Phase.CONNECTING] (opening the socket) → [Phase.LISTENING] (mic streaming to the model) →
 * [Phase.SPEAKING] (model's audio playing, mic muted = half-duplex) → back to LISTENING for a follow-up
 * or [Phase.ENDED] (release the mic; wake re-arms). ENDED is terminal.
 *
 * **Race-free turn end.** A turn is over only when BOTH the server said `turnComplete` AND the player
 * has drained AND all tool calls have received responses ([ConversationState.turnComplete] &&
 * [ConversationState.playbackIdle] && [ConversationState.toolsInFlight].isEmpty()).
 *
 * **Two timers, both justified** (see [AssistantEngine] for the durations):
 *  - **No-speech** — re-armed on each [Event.UserSpeaking], fires [Event.NoSpeechTimeout] after silence;
 *    the only way to release the mic when the user walks away.
 *  - **Stall** — a **dead-air** clock. Policy is entirely in [stallDecision] (Arm / Cancel / None);
 *    [reduce] appends the matching action after each transition. The engine only runs the Handler
 *    timer. Never arm while audio is queued/playing — that reintroduces the mid-sentence cut-off.
 *    Fires [Event.StallTimeout] only for genuine dead air that would otherwise wedge us in SPEAKING
 *    ([Event.StallTimeout] is also ignored while tools are in flight).
 */
enum class Phase { CONNECTING, LISTENING, SPEAKING, ENDED }

/** Things that happen, fed to [reduce]. Sources noted in [AssistantEngine]. */
sealed interface Event {
    /** Socket setup complete — ready to stream. */
    data object Ready : Event

    /** The server transcribed some user speech, or its VAD heard the user start or stop (proxy for "talking"). */
    data object UserSpeaking : Event

    /**
     * Model-side activity proving the turn is not wedged (generating, tool pass, output transcript
     * while already speaking). LISTENING → enter SPEAKING (and arm the dead-air stall) — only from
     * model-generating / tool calls, never from a standalone output-transcript frame: [AssistantEngine]
     * enforces that, mapping an output transcript to this only while already SPEAKING; SPEAKING → re-arm only
     * while playback is idle and no tools are in flight (see [stallDecision]).
     */
    data object ModelActivity : Event

    /** An audio chunk arrived from the model (progress; cancels the dead-air stall watchdog). */
    data object PlaybackBusy : Event

    /** The player's queue drained (this turn's audio finished playing). */
    data object PlaybackIdle : Event

    /** The server marked the model's turn complete. */
    data object TurnComplete : Event

    /** The server interrupted/revised the current turn. */
    data object Interrupted : Event

    /** The no-speech timer fired (user has been silent). */
    data object NoSpeechTimeout : Event

    /** The stall watchdog fired (model produced no audio/completion in time). */
    data object StallTimeout : Event

    /** The socket failed or closed unexpectedly. */
    data object Disconnected : Event

    /** The model wants to invoke on-device tools. */
    data class ToolCallReceived(val calls: List<FunctionCall>) : Event

    /** Tool execution finished — results are ready to send back to the model. */
    data class ToolResultsReady(val results: List<ToolResult>) : Event

    /** The server cancelled tool calls with the given ids. */
    data class ToolCancelled(val ids: List<String>) : Event
}

/** A side effect for [AssistantEngine] to execute. Pure data — the reducer performs none of these. */
sealed interface Action {
    /** Route mic frames to the server and show the recording bar. */
    data object StartForwarding : Action

    /** Stop sending mic frames (half-duplex mute) and hide the bar. */
    data object StopForwarding : Action

    /** (Re)arm the no-speech / walk-away timer. */
    data object ArmNoSpeechTimer : Action

    /** Cancel the no-speech timer. */
    data object CancelNoSpeechTimer : Action

    /** (Re)arm the stall watchdog. */
    data object ArmStallTimer : Action

    /** Cancel the stall watchdog. */
    data object CancelStallTimer : Action

    /** Drop any audio not yet played (the model was interrupted). */
    data object FlushPlayback : Action

    /**
     * Apply side effects deferred until the assistant finished speaking (mute, DND-enable). See
     * [com.portal.assistant.conversation.tools.AfterSpeech].
     */
    data object FireAfterSpeech : Action

    /** End the conversation: close the socket, release the mic, stop the service. */
    data object End : Action

    /** Invoke the listed tools on the tool executor. */
    data class ExecuteTools(val calls: List<FunctionCall>) : Action

    /** Send the tool results back to the model via the backend. */
    data class SendToolResponse(val results: List<ToolResult>) : Action
}

/**
 * @param turnComplete the server has marked the current model turn complete.
 * @param playbackIdle the player has no audio left to play (true when no audio has been produced yet).
 * @param toolsInFlight function-call IDs currently executing on the tool executor. Turn-end and stall
 *   are gated on this being empty — the model must receive all results before the turn can close.
 * @param finalTurn a result marked [ToolResult.finalTurn] was sent to the model, because the user asked to end or
 *   their request expects no reply (a music command that worked): the next turn end ends the conversation instead
 *   of re-listening. A marked result dropped as no longer in flight sets nothing: the model never heard it. Holds
 *   until the conversation ends (an [Event.Interrupted] keeps it).
 * @param answerPending tool results were sent and no answer audio ([Event.PlaybackBusy]) has arrived since. A
 *   [Event.TurnComplete] meanwhile is the tool-call turn's own, not the answer's (Gemini 4 completes that turn
 *   before it hears our response, then answers in a turn of its own; device-checked 2026-12-03), so it ends
 *   nothing; the stall covers a model that never answers. Only audio counts as the answer: an
 *   [Event.ModelActivity] may be a lagging transcript of words spoken before the tool call. A final turn's answer
 *   is its sign-off.
 * @param heldResults results that settled while other calls were still in flight, held back so the model gets the
 *   whole batch in one response once [toolsInFlight] empties. Gemini may send parallel calls as separate toolCall
 *   messages, and it answers every toolResponse with a full reply: sending each result as it settled made it say
 *   the same thing once per call (three lights → three spoken replies; device-checked on gen1 2026-12-06).
 */
data class ConversationState(
    val phase: Phase = Phase.CONNECTING,
    val turnComplete: Boolean = false,
    val playbackIdle: Boolean = true,
    val toolsInFlight: Set<String> = emptySet(),
    val finalTurn: Boolean = false,
    val answerPending: Boolean = false,
    val heldResults: List<ToolResult> = emptyList(),
) {
    /**
     * The results of [event] sent to the model: those still in flight. The rest were cancelled or overtaken by a
     * barge-in (e.g. a future that finished just after cancel(true)), and the model never hears them.
     */
    fun sent(event: Event.ToolResultsReady): List<ToolResult> = event.results.filter { it.id in toolsInFlight }

    /** Results to send once nothing is in flight: those held so far plus [event]'s that are still in flight. */
    fun batch(event: Event.ToolResultsReady): List<ToolResult> = heldResults + sent(event)

    /**
     * Results sent: the model answers them (a final turn with its sign-off), so the turn isn't over yet. Only
     * meaningful when [event] empties [toolsInFlight]: until then nothing is sent.
     */
    fun awaitsAnswer(event: Event.ToolResultsReady): Boolean = batch(event).isNotEmpty()
}

/** The result of [reduce]: the next state and the side effects to run. */
data class Decision(val state: ConversationState, val actions: List<Action>)

/**
 * The transition function. A turn end re-opens the mic for a follow-up, or ends the conversation after a final turn
 * ([ConversationState.finalTurn]). Unknown/out-of-phase events are ignored (no change).
 * Stall Arm/Cancel come only from [stallDecision], appended after the phase transition's actions.
 */
fun reduce(state: ConversationState, event: Event): Decision {
    val body = reduceBody(state, event)
    val decision = stallDecision(state, event)
    // Action.End tears down the engine (clears the timer); a trailing CancelStallTimer would be a no-op.
    if (decision == StallDecision.Cancel && Action.End in body.actions) return body
    val stall = stallActions(decision)
    return if (stall.isEmpty()) body else body.copy(actions = body.actions + stall)
}

/** Phase transitions and non-stall side effects. Stall actions are appended by [reduce]. */
private fun reduceBody(state: ConversationState, event: Event): Decision = when (state.phase) {
    Phase.ENDED -> Decision(state, emptyList())
    Phase.CONNECTING -> connectingBody(state, event)
    Phase.LISTENING -> listeningBody(state, event)
    Phase.SPEAKING -> speakingBody(state, event)
}

private fun connectingBody(state: ConversationState, event: Event): Decision = when (event) {
    Event.Ready -> Decision(
        ConversationState(phase = Phase.LISTENING),
        listOf(Action.StartForwarding, Action.ArmNoSpeechTimer),
    )

    Event.Disconnected -> ended()

    else -> unchanged(state)
}

private fun listeningBody(state: ConversationState, event: Event): Decision = when (event) {
    Event.UserSpeaking -> Decision(state, listOf(Action.ArmNoSpeechTimer))

    Event.ModelActivity -> Decision(
        state.copy(phase = Phase.SPEAKING),
        listOf(Action.StopForwarding, Action.CancelNoSpeechTimer),
    )

    is Event.ToolCallReceived -> {
        // Model took the turn via a tool call (no audio yet). Same mic mute as ModelActivity.
        // Stall arm is [stallDecision]'s LISTENING ToolCallReceived row.
        val newIds = state.toolsInFlight + event.calls.map { it.id }
        Decision(
            state.copy(phase = Phase.SPEAKING, toolsInFlight = newIds),
            listOf(Action.StopForwarding, Action.CancelNoSpeechTimer, Action.ExecuteTools(event.calls)),
        )
    }

    // NoSpeechTimeout ends the conversation. NOTE: this is NOT purely server-driven — before dispatching
    // it, AssistantEngine applies a bounded local-energy *grace* (NoSpeechGrace) that defers the timeout
    // while the mic still hears the user, so a follow-up started late in the window isn't dropped before
    // its transcript arrives. Don't "simplify" on the assumption that only a server transcript keeps the
    // mic open — that grace is deliberate (and capped so noise can't pin the mic).
    Event.NoSpeechTimeout, Event.Disconnected -> ended()

    else -> unchanged(state)
}

private fun speakingBody(state: ConversationState, event: Event): Decision = when (event) {
    Event.PlaybackBusy -> Decision(state.copy(playbackIdle = false, answerPending = false), emptyList())

    Event.ModelActivity -> Decision(state, emptyList())

    Event.PlaybackIdle -> {
        val drained = state.copy(playbackIdle = true)
        // Both conditions met → end/re-listen. Otherwise stay SPEAKING; stall arm/cancel from
        // [stallDecision].
        if (drained.turnComplete) endOfTurn(drained) else Decision(drained, emptyList())
    }

    Event.TurnComplete -> turnCompleteBody(state)

    Event.Interrupted -> {
        // Flush leaves us idle with no tools — always dead air until the model resumes.
        val cleared = state.copy(
            turnComplete = false,
            playbackIdle = true,
            toolsInFlight = emptySet(),
            answerPending = false,
            heldResults = emptyList(),
        )
        Decision(cleared, listOf(Action.FlushPlayback))
    }

    // Stall is gated: ignore while tools are in flight (the model is waiting for results, not dead).
    Event.StallTimeout -> if (state.toolsInFlight.isNotEmpty()) unchanged(state) else stalledTurnEnd(state)

    Event.Disconnected -> ended()

    is Event.ToolCallReceived -> {
        // Additional tool calls mid-turn (chained rounds or parallel calls).
        val newIds = state.toolsInFlight + event.calls.map { it.id }
        Decision(
            state.copy(toolsInFlight = newIds),
            listOf(Action.ExecuteTools(event.calls)),
        )
    }

    is Event.ToolResultsReady -> {
        val remaining = state.toolsInFlight - event.results.map { it.id }.toSet()
        drain(state, remaining, state.sent(event))
    }

    is Event.ToolCancelled -> drain(state, state.toolsInFlight - event.ids.toSet(), emptyList())

    else -> unchanged(state)
}

/** Before the answer to our results has begun, a turnComplete is the tool-call turn's own: it ends nothing. */
private fun turnCompleteBody(state: ConversationState): Decision =
    if (state.answerPending) unchanged(state) else endOfTurn(state.copy(turnComplete = true))

/**
 * Calls left [remaining] in flight; [settled] are the newly settled results the model should hear. While any call is
 * still in flight they are held ([ConversationState.heldResults]); the last one to settle sends the whole batch in
 * one [Action.SendToolResponse]. A cancel that empties the set sends what was held.
 */
private fun drain(state: ConversationState, remaining: Set<String>, settled: List<ToolResult>): Decision {
    val batch = state.heldResults + settled
    if (remaining.isNotEmpty()) {
        return Decision(state.copy(toolsInFlight = remaining, heldResults = batch), emptyList())
    }
    // Sent results owe an answer: the turn now ends on the answer's own turnComplete (or the stall).
    val awaitsAnswer = batch.isNotEmpty()
    val next = state.copy(
        toolsInFlight = remaining,
        heldResults = emptyList(),
        turnComplete = state.turnComplete && !awaitsAnswer,
        finalTurn = state.finalTurn || batch.any { it.finalTurn },
        answerPending = state.answerPending || awaitsAnswer,
    )
    val send = if (awaitsAnswer) listOf(Action.SendToolResponse(batch)) else emptyList()
    // If turnComplete + idle were already true, tools were the only blocker — end now.
    val ended = endOfTurn(next)
    return Decision(ended.state, send + ended.actions)
}

/**
 * A stalled turn (no audio/completion in time): flush the partial audio, then re-listen, or end after a final turn.
 * [Action.FireAfterSpeech] applies any deferred mute/DND — a wedged turn still honours the request (the
 * confirmation already drained, since the stall only arms while nothing is playing).
 * Stall cancel is appended by [reduce] via [stallDecision].
 */
private fun stalledTurnEnd(state: ConversationState): Decision = if (state.finalTurn) {
    Decision(ConversationState(phase = Phase.ENDED), listOf(Action.FireAfterSpeech, Action.End))
} else {
    Decision(
        ConversationState(phase = Phase.LISTENING),
        listOf(Action.FireAfterSpeech, Action.FlushPlayback, Action.StartForwarding, Action.ArmNoSpeechTimer),
    )
}

/**
 * Finish the turn once all three conditions hold: turnComplete, playbackIdle, no tools in flight.
 * Re-listen, or end after a final turn. Otherwise keep waiting. [Action.FireAfterSpeech] is
 * first so a deferred mute/DND applies the instant the confirmation finished playing — and, on the End path, before
 * teardown.
 * Stall cancel is appended by [reduce] via [stallDecision].
 */
private fun endOfTurn(state: ConversationState): Decision {
    if (!(state.turnComplete && state.playbackIdle && state.toolsInFlight.isEmpty())) {
        return Decision(
            state,
            emptyList(),
        )
    }
    return if (state.finalTurn) {
        Decision(ConversationState(phase = Phase.ENDED), listOf(Action.FireAfterSpeech, Action.End))
    } else {
        Decision(
            ConversationState(phase = Phase.LISTENING),
            listOf(Action.FireAfterSpeech, Action.StartForwarding, Action.ArmNoSpeechTimer),
        )
    }
}

private fun ended(): Decision = Decision(ConversationState(phase = Phase.ENDED), listOf(Action.End))

private fun unchanged(state: ConversationState): Decision = Decision(state, emptyList())
