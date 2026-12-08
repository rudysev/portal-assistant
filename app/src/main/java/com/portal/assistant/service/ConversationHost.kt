package com.portal.assistant.service

import com.portal.assistant.conversation.Conversation
import com.portal.assistant.conversation.Trigger
import com.portal.commons.DebugLog

/** What [ConversationHost] tells wake about a conversation; [com.portal.assistant.wake.ForegroundWake] in the app. */
interface ConversationWake {
    /** A conversation is about to open the mic — the single slot — so stop listening first. */
    fun conversationStarting()

    /** A conversation ended, or a Trigger was refused before one opened: re-arm if still on screen. */
    fun conversationEnded()
}

/** What [ConversationHost] shows the user outside a conversation: the hub's notice banner and transcript. */
interface ConversationNotices {
    /** Show [notice] (a refusal) on the banner. */
    fun postNotice(notice: String)

    /** Clear the transcript back to the greeting. */
    fun clearHistory()
}

/**
 * [AssistantService]'s own rules: standby ↔ at most one [Conversation]. A trigger while one is live starts nothing; a
 * refused trigger posts its notice and re-arms wake; a call ends the live conversation and refuses triggers until it's
 * over; every way back to standby (the conversation's own end, [end],
 * [newConversation]) refreshes the notification and re-arms wake. It never decides how a conversation opens or runs:
 * the only refusal rule is the engine's. Every call, and `onEnded`, runs on the main thread.
 */
class ConversationHost(
    private val buildConversation: (onEnded: () -> Unit) -> Conversation,
    private val conversationWake: ConversationWake,
    private val conversationNotices: ConversationNotices,
    private val onActiveChanged: (active: Boolean) -> Unit,
) {
    private var conversation: Conversation? = null
    private var inCall = false

    /**
     * A call (phone or video, ringing or active) started or ended. A call always wins the mic: one that starts ends
     * the live conversation, and no trigger starts one until it's over ([start] refuses with [ON_A_CALL]).
     */
    fun callChanged(inCall: Boolean) {
        if (inCall == this.inCall) return
        this.inCall = inCall
        if (inCall && conversation != null) {
            DebugLog.log("call started → ending the conversation")
            end()
        }
    }

    val live: Boolean get() = conversation != null

    fun start(trigger: Trigger) {
        // Idempotent: a trigger (tap or wake) while a turn is already live is a no-op — a deliberate product
        // choice. This holds in BOTH phases: during SPEAKING (half-duplex, mic muted, no barge-in) and during
        // LISTENING/multi-turn re-listen (a second wake/tap can't start a parallel conversation or "refresh"
        // the turn — the user just keeps talking).
        when {
            conversation != null -> Unit

            inCall -> {
                DebugLog.log("AssistantService START (trigger=${trigger.logLabel}) refused — on a call")
                conversationNotices.postNotice(ON_A_CALL)
            }

            else -> open(trigger)
        }
    }

    /** Free the mic slot, build and start a conversation; a refused one posts its notice and re-arms wake. */
    private fun open(trigger: Trigger) {
        conversationWake.conversationStarting() // free the single mic slot before the conversation opens it
        val builtConversation = buildConversation {
            // The engine has already torn down (mic released, bar hidden) before this fires.
            DebugLog.log("conversation ended → standby")
            returnToStandby()
        }
        // The "AssistantService …" log lines keep their pre-host wording: the latency method greps debug.txt for
        // them.
        DebugLog.log("AssistantService START (trigger=${trigger.logLabel}) → conversation")
        val refusal = builtConversation.start(trigger)
        if (refusal != null) {
            conversationNotices.postNotice(refusal.notice)
            conversationWake.conversationEnded() // nothing opened — re-arm if still on screen
            return
        }
        conversation = builtConversation
        onActiveChanged(true)
    }

    /**
     * End the current turn (if any) but stay in standby. Idempotent. [Conversation.stop] tears down **without**
     * invoking `onEnded`, so this external-stop path runs the same [returnToStandby] cleanup itself.
     */
    fun end() {
        DebugLog.log("AssistantService STOP → standby")
        conversation?.stop() // releases mic + hides bar; does NOT call onEnded
        returnToStandby()
    }

    /**
     * "New conversation": tear the current turn down, then clear the on-screen transcript. Both run on the main
     * thread in order (after the synchronous [Conversation.stop]), so a still-live engine can't repopulate the hub
     * after the clear — the race a UI-thread `stop()` + `clearHistory()` would have.
     */
    fun newConversation() {
        end()
        conversationNotices.clearHistory()
    }

    /** The service is going away: stop the conversation but skip [returnToStandby] — its notification is moot. */
    fun close() {
        conversation?.stop()
        conversation = null
    }

    /** Back to standby: drop the conversation, restore the idle notification, re-arm wake. */
    private fun returnToStandby() {
        conversation = null
        onActiveChanged(false)
        conversationWake.conversationEnded()
    }

    companion object {
        /** The notice for a trigger refused during a call. */
        const val ON_A_CALL = "Jarvis is off during a call."
    }
}
