# CLAUDE.md — Portal-Assistant

**Jarvis**: voice assistant for Meta Portal, `com.portal.assistant`. gen1 = API 28, gen2 = API 29; minSdk 28 /
targetSdk 29 / compileSdk 36; no GMS. Gemini Live (`gemini/GeminiModel`: Gemini 2.5 with `googleSearch`, or
Gemini 4 without; function calling on both) or an opt-in LAN Pipecat host, behind the `VoiceBackend` seam.
Multi-turn voice + Compose chat UI built, incl. a **final turn** (`portal.end_conversation`: the user asks to
end → ends at turn end). Deferred: better ASR, weather glance. Human docs: `README.md`.

## Read on demand

- `docs/architecture.md` — before changing `conversation/`, `gemini/`, `local/`, `audio/`, tools or the service:
  per-component contracts, built-in tool list, `play_music` routing, full layout.
- `docs/ui.md` — before changing `ui/`: idle/connecting/transcript states, session entry model, paced word
  reveal, Settings (voice preview, Sounds), reduce-motion handling.
- `docs/tooling.md` — when Lint/detekt/ktlint/hooks/CI fail, or bumping a tool version.
- `docs/history.md` — phase history, provenance, known-limitation detail, API key provisioning flow.
- `docs/adr/` — decisions: 0001 ktlint, 0002 silenced capture loss, 0003 one wake engine, **0004 one app + PiP
  anchor** (read before touching wake, the anchor or the installer's hands-free steps).
- `docs/agents/` — issue tracker (`.scratch/<feature>/issues/`), triage labels (`Status:` line), domain docs
  (`GLOSSARY.md`, `docs/adr/`).

## Commands

```bash
./gradlew check           # unit tests + Lint + detekt + ktlint; pre-push runs this
./gradlew formatKotlin    # fix ktlint style
./gradlew assembleDebug   # JDK 21 + Android SDK
./gradlew buildHealth     # after any dependency change (CI job, not in check)
./setup.sh                # install, grant mic + overlay, prompt for API key; --key-only <KEY> non-interactive
./setup.sh --tavily-key-only <KEY>   # only (re)stage the optional Search key (Web search) on an installed app
npx -y @meta-quest/hzdb adb shell "cat /sdcard/Android/data/com.portal.assistant/files/debug.txt"
scripts/hey-jarvis-check.sh ["case"]  # device acceptance: Mac says "hey jarvis" at 60%; PASS = wake START + silenced:0
scripts/hey-jarvis-check-test.sh      # its log-filtering tests (no device)
scripts/installer-test.sh             # install.sh/install.ps1/setup.sh against a stand-in adb (no device)
```

A bare "warnings found and -Werror specified" is a Kotlin compiler warning: rerun with `--info` to see it.

## Architecture map

Pure reducer + thin I/O shell. Logic lives in pure, JVM-unit-tested classes; Android/I/O shells stay thin.

| Piece | Contract |
|---|---|
| `service/AssistantService` | Resident `START_STICKY` foreground host: `prewarm()`, notification, Intent dispatch (`TriggerExtras`). Its rules live in pure `ConversationHost`: standby ↔ one conversation, posts refusals, re-arms wake. Never decides how a conversation opens/runs. |
| `conversation/AssistantEngine` | One conversation, Trigger → end, discarded after. Collaborators injected via four ports (`EnginePorts.kt`: clock, audio, sink, opening reads; adapters in `AndroidEnginePorts.kt`, wired by `create`). `EngineAudio` starts the conversation's **Hush** (`audio/AudioFocusHush`, one per conversation) before the mic opens and lifts it at teardown after the mic closes; never reads whether it's held. All state on **one thread** (`EngineClock`); every callback posts an event (no locks). Every `BackendEvent` reaction lives in `onBackendEvent`. Never touches wake, notifications, standby. |
| `ConversationState.reduce(state, event)` | CONNECTING → LISTENING → SPEAKING → ENDED. Turn end = `turnComplete && playbackIdle && no tools in flight`: re-listens, or ends after a final turn. |
| `ConversationOpening.refusalFor` + `open(Trigger, OpeningInputs)` | `refusalFor` is the **only** credential rule, asked before the engine builds anything; `open` → `Opening`. Pure (no clock/I/O). Mic tap resumes; chip / "+" / wake start fresh. |
| `MicGate` | Entire mic frame path: tone suppression → half-duplex mute → connect buffer (50 frames) → `MIC_GAIN` → speech-heard. Pure, never reads a clock. |
| `backend/VoiceBackend` + `Backends.kt` | Model-neutral seam: one `Listener.onEvent(BackendEvent)` (incl. `Failed`/`Closed`); the engine's `onBackendEvent` says what each means to the conversation. `Backends.kt` is the only `conversation/` file importing `gemini`/`local`. `WebSocketVoiceBackend` is the only socket owner (setup gate, `ModelGenerating` before a turn's first `Audio`); each backend supplies a pure `WireFormat`. |
| `tools/ToolRunner` | N calls in → one ordered list of N results out, each settled once (cancel → `{"error":"cancelled"}`), nothing after `dispose()`. Routing: built-ins, then external providers. |
| `tools/music/Music` | The four music tools behind two ports (`MediaSessions`, `MusicApps`). Owns their JSON, their final turn and the hush rules (pause = `Hush.keepPaused`; `now_playing` hushed = playing). |
| `tools/AfterSpeech` + `DeferredToggle` | Effects that silence playback (mute, DND) fire at turn end, not on a delay. |
| `ConversationHub` | Session/`audioLevel`/`notice` bridge to UI. Orange bar gated by `ui/UiVisibility.inForeground`. |
| `wake/ForegroundWake` + `PipAnchorActivity` | Every foreground-wake rule in one class: arm/pause on "counts as foreground", model download, drop retry, asking for the PiP anchor (re-pin backoff), hands-free switch, pausing for calls, deaf reporting. The anchor activity only enters PiP and reports its visibility. |
| `:commons` / `:commons-android` | Capture and wake modules (from portal-commons, history kept, packages `com.portal.commons*`): `PcmCapture` (capture requests, capture loss), `WakeMicEngine` (one Vosk wake detector for "hey jarvis"). Terms in `GLOSSARY.md`. |

## Hard rules

- **Two conversation timers only**: no-speech and stall. Foreground wake's only delays are the capture drop retry and
  the PiP anchor re-pin backoff (5 s doubling to 300 s) with its 10 s answer wait, each justified in `ForegroundWake`;
  the service's only one is the 250 ms call watch (`AssistantService`). Any new delay needs a justification, not a
  guess.
- **Stall is arm-on-drain**, decided only by `stallDecision` (`StallDecision.kt`): arms when nothing plays and no
  tools run; cancels while audio flows. Audio is queued ahead of realtime, so keep the stall off transcript/
  generating events and off time-since-last-received-chunk — both cut long answers mid-sentence.
- **Wake is our own, on every Portal**: "hey jarvis" (fixed) comes only from our Vosk detector
  (`wake/ForegroundWake`), **foreground-only** (current firmware on gen1 and gen2 silences a background mic): main
  screen resumed or the **PiP anchor** (`PipAnchorActivity`, pinned at standby) visible (ADR 0004: the Portal's
  `ProcessPolicy` silences an app with no visible activity). Don't remove the anchor. No second wake app, no
  wake-word discovery. Vosk model downloads at runtime, not bundled. **Hands-free** off releases the wake mic and
  unpins the anchor; deaf is reported, never silent.
- **One mic slot**: Foreground wake pauses its detector before a conversation opens the mic and re-arms at its end.
  A conversation holds the mic only while live; keep `AudioRecord` open across turns (muted while SPEAKING).
- **Calls always win** (audio mode not `MODE_NORMAL`, polled by the service's call watch): wake pauses, a live
  conversation ends, triggers are refused until the call ends. Don't delete it as "hand-off code" (ADR 0004).
- **Background trigger = orange bar only** (`RecordingOverlay`); the main screen opens only when the user opens it.
  Asleep it is voice only: never turn the screen on for a wake.
  The PiP anchor is the one exception to showing UI unasked: controlless, switchable off (ADR 0004; gen1 PiP has no close).
- **Orange bar only while LISTENING.**
- **Mic**: `VOICE_RECOGNITION`, 16 kHz mono, no effects. Audio contract: 16 kHz in / 24 kHz out PCM.
- **Gain only the conversation stream** (`PcmGain`), never wake capture (processing there could hide a *silenced* capture loss).
- **Settings**: opening settings (backend, model, speaker, tone, location) are read once per conversation; a tool
  reads its own setting when it runs.
- **Contracts**: `ToolContract` is local to this app, not a shared dep. There is no inbound wake contract.
- **API key is BYOD**: `BuildConfig.GEMINI_API_KEY` stays blank.
- **Lint/detekt/ktlint**: warnings are errors, no baselines. Suppress inline only, with a reason comment. 120-col
  lines. TODO/FIXME/STOPSHIP comments fail detekt.
- **Bump together** (in this repo): detekt plugin ↔ compose-rules ↔ pre-commit `DETEKT_VERSION`; ktlint CLI 1.8.0 ↔
  kotlinter 5.7.0. One copy of each config (`config/detekt/detekt.yml`, `.editorconfig`, `.shellcheckrc`,
  `.githooks/`); Lint/detekt/Kotlin-warning settings for `:app` and the modules live once, in the root build.
- **CI job names** `build`, `shellcheck`, `build-health` are required by branch protection: keep them.

## Known limitations (don't "fix" by misdiagnosis)

- A one-breath wake ("hey jarvis what's the weather") never starts a conversation: the wake detector gates on the
  discrete phrase. Not server VAD, not the connect buffer.
- Transcript markdown is stripped to plain text on purpose (word-sliceable for the paced reveal).
- The persistent notification (the resident service) and the PiP anchor in the corner are the accepted cost of
  staying warm and of hearing "hey jarvis" with another app in front.
- Room distance (~4 m) relies on `MIC_GAIN`: handset mic only.

## Grilling (`/grill-with-docs`)

One question at a time, then stop for the answer. Implement only with the user's explicit permission.
