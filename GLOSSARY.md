# Portal-Assistant

Jarvis, a voice assistant for the Meta Portal. A conversation is powered by a pluggable backend (cloud
Gemini or a local LAN host).

## Language

### Backend & speech

**Voice backend**:
The engine that powers a conversation — Gemini (cloud) or a local voice host on the LAN.
_Avoid_: Voice (on its own), provider

**Credential**:
What the selected voice backend needs before a conversation can open — a Gemini API key, or a local server
address. With none set, no conversation opens and Jarvis says it isn't set up yet.
_Avoid_: Key (on its own), config

**Speaker**:
A named prebuilt voice the Gemini voice backend speaks with (e.g. Charon, Kore), labelled Male or Female.
Only exists for the Gemini voice backend.
_Avoid_: Voice, Gemini voice, voice name

**Chosen speaker**:
The Speaker saved in Settings; every Gemini conversation speaks with it, however the conversation started.
_Avoid_: Default speaker, default voice, selected voice

**Server default**:
No Speaker chosen — Gemini picks its own voice. Every install starts here, and the user can return to it.
_Avoid_: Default speaker, Puck (not known to be Gemini's default), none

**Model**:
The Gemini model a conversation runs on, chosen in Settings (Gemini 2.5, the default, or Gemini 4), and called by
that name everywhere it's shown. Read when a
conversation opens, so a change applies to the next one. Only exists for the Gemini voice backend.
_Avoid_: Backend (that's Gemini vs local), engine, version

**Lookup**:
Jarvis fetching live information (weather, news, scores, prices, opening hours) while it answers: Google Search,
Web search or Weather. A conversation only has the lookups decided when it opens. When Jarvis can't look something
up, it says "I can't check that" rather than guessing.
_Avoid_: Grounding, ground search

**Google Search**:
The lookup some models offer natively (Gemini 2.5 today). A model with it gets no other lookup.
_Avoid_: Grounding, ground search

**Web search**:
Jarvis's own lookup for live information, in a conversation without Google Search (Gemini 4; the local
backend gets no lookups). Only with a Search key.
_Avoid_: Google Search (that's the model's own)

**Search key**:
The user's own key for Web search, added in Settings or by `setup.sh`, like the Gemini API key.
_Avoid_: Tavily key

**Weather**:
Jarvis's own weather lookup, in a conversation without Google Search. Needs no key. With no place named, it's for the
location set in Settings, else the one found from the network.
_Avoid_: Weather glance (that's the deferred idle-screen feature)

### Conversation

**Conversation**:
One exchange with Jarvis, from its trigger until the user goes silent, asks to end it, or the connection drops.
Multi-turn: after each answer Jarvis listens again for a follow-up. At most one conversation runs at a time.
_Avoid_: Session, turn (a turn is one side's part of a conversation)

**Turn**:
One side's part of a conversation — the user speaking, or Jarvis answering. A conversation is a run of
alternating turns: Jarvis listens for the user's turn, answers in its own, then listens again.
_Avoid_: Message, exchange, utterance

**Turn end**:
The moment Jarvis's turn is over: the voice backend has finished the answer, all of it has been heard, and
every action it asked for (a timer, a volume change) has been carried out — whichever of those happens last.
Only then does Jarvis listen again (or the conversation end).
_Avoid_: Turn complete (that's only the voice backend's part), done

**Final turn**:
A Jarvis turn after which the conversation ends at turn end instead of Jarvis listening again — because the user
asked to end it, or because their request expects no reply (a music command). Jarvis still finishes speaking it.
It's final only once Jarvis has been told it is: if the user speaks again before the request's result reaches Jarvis,
nothing ends, even if the action (a pause) already ran.
_Avoid_: Goodbye (that's only one way to ask), fast-exit, hang-up, last turn

**Music command**:
A request to start or steer playback: play something, resume, pause, skip, go back, set repeat. Asking what's
playing is not one; it expects an answer. During a conversation the music is under a **Hush**; a pause
outlasts it.
_Avoid_: Media command (too broad), music request

**Hush**:
Other apps' audio (music, videos) going quiet for the length of a conversation, so the mic hears only the user.
It starts when the conversation starts — whatever its trigger — and lifts when it ends, however it ends; each app
then resumes on its own. A pause music command during a conversation outlasts the hush: that app stays paused.
Best effort: an app that ignores it keeps playing, and the conversation runs the same either way.
_Avoid_: Mute, pause, duck, audio focus (that's how, not what)

**Transcript**:
The conversation's turns as shown on screen, in words. While Jarvis is speaking, its turn appears word by word
in step with the audio actually heard — not every word streamed, only what has been heard so far.
_Avoid_: Chat, history, log

**Orb**:
The glowing circle that grows and brightens with the sound of the conversation: the user's voice while Jarvis
listens, Jarvis's voice while Jarvis answers. It's large and centred until something has been said, then small and
beside the End button once there's a transcript.
_Avoid_: Visualizer, waveform, bubble

**Standby**:
Jarvis is ready between conversations: no conversation holds the mic (only **foreground wake** may be listening for
the wake word), and the next trigger starts a conversation without delay.
_Avoid_: Idle (that's the home screen), sleep

### Starting a conversation

**Trigger**:
What starts a conversation — exactly one of the wake word, a mic tap, or a suggestion chip. Everything else
about how the conversation opens (resume or fresh, voice query or not, Listening tone or not) follows from
which one it was.
_Avoid_: Source, entry point

**Opening**:
How one conversation begins, decided from its trigger: resume or fresh, whether the first turn is spoken or a
suggestion chip's text, whether the Listening tone plays, and what Jarvis is told up front. A conversation
without a credential gets no opening — it's refused.
_Avoid_: Plan, setup, start

**Wake word**:
The trigger of saying "hey jarvis". Always starts a fresh conversation.
_Avoid_: Hotword, wake (on its own)

**Foreground wake**:
Jarvis listening for the wake word itself, on any Portal, while Jarvis counts as foreground — its main screen is in
front or the **PiP anchor** is pinned. The Portal silences the mic of an app with nothing visible, so it pauses
whenever neither is true, and during a call (a call always wins the mic). It keeps listening while the Portal sleeps (screen off or screen saver), if Jarvis counted
as foreground when it fell asleep: the Portal keeps that mic, and the anchor stays pinned. A wake while asleep is
voice only: Jarvis doesn't turn the screen on, so the orange bar stays unseen. It needs a one-time download of the wake model first, and stays off for the rest of the
session if that model can't be set up.
_Avoid_: Wake detector (that's the part that hears the phrase), hotword, hands-free mode

**PiP anchor**:
Jarvis's small picture-in-picture window in the bottom-right corner, showing the resting **Orb**. It exists only to
keep Jarvis counted as foreground with another app in front, so the wake word and the conversation it starts hear
real audio. Pinned when Jarvis comes up to standby; expanding it opens the main screen. Where the PiP menu offers a
close, closing it dismisses it; on gen1 it has none (and dragging doesn't dismiss), so the **Hands-free** switch is
how a user removes it.
_Avoid_: Overlay, floating window, bubble, PiP (on its own)

**Hands-free**:
Starting a conversation with the wake word rather than a tap. A Settings switch, on by default: on, Jarvis runs
**foreground wake** and keeps the **PiP anchor** pinned; off, it does neither, and a mic tap is the way in.
_Avoid_: Always listening, voice wake

**Deaf**:
Hands-free is on but Jarvis can't hear the wake word: the **PiP anchor** is lost, or the Portal is silencing
the mic while Jarvis counts as foreground. Jarvis says so, with the reason, on the idle home; a mic tap still works.
_Avoid_: Wake off (that's hands-free switched off), muted

**Mic tap**:
The trigger of tapping the mic in the app. Resumes the on-screen conversation if there is one.
_Avoid_: Tap-to-talk, tap (on its own)

**Suggestion chip**:
The trigger of tapping a suggested question on the idle home; its text is sent as the first turn. Always starts
a fresh conversation.
_Avoid_: Chip (on its own), suggestion

**Voice query**:
A conversation whose first turn is spoken — started by the wake word or a mic tap, never a suggestion chip.

**Resume**:
Continuing the conversation still on screen, so Jarvis keeps its context. Only a mic tap resumes.
_Avoid_: Continue, restore

### Mic

**Connect buffer**:
The mic audio captured while a voice conversation's connection to the voice backend is still opening, kept so
the user's opening words aren't lost, and sent ahead of the live audio once Jarvis starts listening. Only for a
voice query (wake word or mic tap), never for a suggestion chip; holds at most the most recent ~5 s.
_Avoid_: Pre-roll, connect window (the time, not the audio), buffer-while-connecting

**Capture request**:
The span during which a mic user (**foreground wake** or a conversation) wants capture running: from a start that
begins it to the next pause, close or **capture loss**. A start while a request is open joins it, unless it brings a
different listener, which ends the open request and begins a new one.
_Avoid_: Generation, run (one capture thread may rebuild its device several times within a request)

**Capture loss**:
Capture not running, or running but delivering no audio, during a **capture request** for a reason the mic user
didn't ask for. It ends the request, and is reported at most once per request with one of three causes: **not
granted** (the mic could not be opened), **dropped** (capture was running and died, including a failed rebuild) or
**silenced** (capture runs but delivers only digital silence, except while the Portal plays audio: gen2 zeroes the
mic while its speaker plays loud, an echo gate, which is no loss).
_Avoid_: Capture stopped (a requested pause also stops capture), mic error

### Wake detection

**Wake model**:
The Vosk acoustic model the **Decoders** are built from, downloaded once on first run and unpacked on the Portal.
_Avoid_: Model (on its own, that's the Gemini **Model**), model dir

**Decoder**:
Vosk's streaming speech recognizer, built for one grammar, that turns audio frames into partial and final decodes.
_Avoid_: Recognizer (overloaded with the Vosk class and the old wrapper)

**Wake detector**:
What turns captured frames into wakes once the **wake model** has loaded: it adopts the model when it arrives, holds
the **pre-ready buffer** until then and replays it afterwards, and feeds every frame outside the **handoff cooldown**
to the **wake decoder**.
_Avoid_: Detector engine, recognizer

**Wake decoder**:
One **Decoder** for "hey jarvis", and the judgement of each decode it finalizes as a wake, a near-miss or nothing. It
bounds the **lattice** with the **idle reset**.
_Avoid_: Decoder session, recognizer

**Lattice**:
The Decoder's in-memory hypothesis state for the current utterance; it grows until a natural endpoint or a reset
bounds it.
_Avoid_: Current utterance buffer

**Idle reset**:
A backstop reset of the Decoder that bounds the **lattice** when no natural endpoint has done so for too long.
_Avoid_: Periodic reset, lattice flush

**Handoff cooldown**:
The window after a wake during which the **wake detector** ignores every frame, so no second wake arises before
**foreground wake** pauses capture to hand the mic to the conversation.
_Avoid_: Fire cooldown, de-dupe window

**Pre-ready buffer**:
The most recent frames captured while the **wake model** is still loading, held so they can be replayed once it is
ready.
_Avoid_: Flush buffer (replaying it is a "replay", not a "flush")

### Sounds

**Listening tone**:
A short, soft sound played when a voice conversation starts, at the moment the mic begins capturing audio
that will be sent to the voice backend. Played for the wake word and a mic tap, never for a suggestion chip,
and not when the mic reopens for a follow-up. On by default; the user can turn it off in Settings.
_Avoid_: Chime, beep, earcon, wake sound

**Timer chime**:
The bell sound played when a timer finishes.
_Avoid_: Chime (on its own), alarm, tone

### Motion

**Remove animations**:
Android's system-wide setting asking apps to stop non-essential motion. Jarvis has no setting of its own. When
it's on, looping decoration holds still, while anything that shows live information (the **Orb**, a loading
spinner) keeps moving.
_Avoid_: Reduce motion, animations off
