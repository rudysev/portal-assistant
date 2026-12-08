# 0004: One app, hands-free through a PiP anchor

**Status:** accepted (2026-12-05). Replaces the portal-wake hand-off; supersedes portal-wake's settled note that
hands-free wake on Android 10 needs a privileged install.

## Context

Jarvis used to be three repos and two apps: portal-wake listened for "hey jarvis" in a background foreground service
and handed the mic to Jarvis, portal-commons held the shared capture and wake code, and a portal-apps workspace pinned
them as submodules. gen2 (Android 10) already silenced portal-wake, so there Jarvis listened itself, but only while its
own screen was in front.

Then "hey jarvis" stopped working on the Portal+ gen1. Current Meta firmware on gen1 (`…/1041552900018050`, and the
`…/1041515800015050` build before it) carries the same `ProcessPolicy` in its `AudioPolicyService` that gen2 has: an
app that doesn't own a **visible activity** gets exact digital silence from the mic, even as a microphone foreground
service and even as the only app recording. Meta installs these updates silently.

Evidence, on a Portal+ gen1 on `1041552900018050`:

- Every portal-wake open logged `startInput(… silenced:1 …)`, and the audio server marked its track `Sil = s`. The
  same app with a resumed or picture-in-picture activity got `silenced:0`.
- Reproduced with portal-wake builds from July (2.3.0) to 2.4, after `adb reboot` and after a power cycle.
- Changing the audio source (voice recognition, mic, default, camcorder, voice communication, unprocessed) didn't help,
  and neither did forcing the UID active through `cmd media.audio_policy`.
- The policy's privileged exemption needs `com.facebook.alohasdk.permission.RECORD_AUDIO_PRIVILEGED`, which no
  installed package declares.
- With Jarvis's activity pinned in picture-in-picture and the launcher in front (and tapped), every mic open was
  `silenced:0` and Jarvis heard and answered speech. A freeform window did not survive: touching the launcher hides it
  and the policy silences the app at once.
- Public reports agree: Ava-Pro #235 (the same `ProcessPolicy` on gen2), portal-root-kiosk-satellite #44
  (`1041552900018050` is the latest gen1 firmware) and kiosk-satellite #1501 (the same gate on the camera).

## Decision

Jarvis is the only app, on every Portal.

- **Foreground wake** listens for "hey jarvis" itself, on gen1 and gen2 alike, while Jarvis **counts as foreground**:
  its main screen is resumed or the **PiP anchor** is visible.
- The **PiP anchor** is a separate, controlless activity (its own task, out of recents) that enters picture-in-picture
  at once, at the smallest size Android allows, in the bottom-right corner, showing the resting Orb. Jarvis pins it
  when it comes up to standby and whenever it is lost away from the main screen, after a delay that backs off on
  repeated losses (5 s doubling to a 300 s cap). An ask that the anchor doesn't answer within 10 s (or the current
  delay, if longer) counts as a loss: 10 s clears Android's 5 s hold on starts right after Home. Coming back to the main screen resets the backoff on purpose: the user returned, so the next
  loss is a fresh one, not more of the same fight. Expanding it opens the main screen. Where the PiP menu offers a
  close, closing it counts as dismissing it; the gen1 PiP menu has only expand (no close or settings button) and
  dragging it to an edge doesn't dismiss it, and the gen2 menu draws only a dim scrim, so on both the Hands-free
  switch is how a user gets rid of it.
- **Pinning uses a hidden-API fallback.** gen1 firmware hides `FEATURE_PICTURE_IN_PICTURE` from apps
  (`hasSystemFeature` is false in-process although `pm list features` lists it), and Android 9's
  `Activity.enterPictureInPictureMode` checks that feature in-process and returns false without asking the system,
  which does support PiP. So `PipEntry` tries the public API first, then calls the activity manager's
  `enterPictureInPictureMode(token, params)` by reflection (hidden API, lint suppressed with the reason). This is
  what pins the anchor on gen1. On API 29 the fallback goes through `ActivityTaskManager` instead. gen2 hides the
  feature in-process the same way, so that path is what pins the anchor there too (verified on a Portal gen2,
  `QKQ1.210213.001/3051355900018050`, Dec 2026: 327×184 px, bottom-right of the 1280×800 screen).
- A **Hands-free** setting (on by default) turns all of this off: off releases the wake mic, removes the anchor and
  stops asking for it. A mic tap works either way.
- When hands-free is on but Jarvis can't hear the wake word (the anchor is lost, or the Portal silences the
  mic while Jarvis counts as foreground), it is reported as **deaf**, with the reason, on the idle home.
- "hey jarvis" is the only wake word, fixed in the app. There is no wake-word discovery and no wake contract.
- portal-commons' code is this repo's `:commons` and `:commons-android` modules, imported with its history. The
  installer installs only Jarvis, removes portal-wake when it finds it, and keeps Meta's "Hey Alexa" detector off.
  portal-wake, portal-commons and the portal-apps workspace are left as they are and no longer developed.

## Rules this replaces

- **"Wake by device: gen1 = portal-wake hands off; gen2 = foreground-only"** is replaced by "Wake is our own, on every
  Portal": foreground wake, counting the PiP anchor as foreground.
- **"No 'done' signal: portal-wake reclaims by detecting we stopped recording"** goes away: foreground wake pauses its
  own detector before a conversation opens the mic and re-arms at its end. **Calls still win** (amended Dec 2026):
  the first cut deleted portal-wake's whole mic arbiter as hand-off code, and with it the call stand-down, so Jarvis
  held the mic through Portal calls on gen1. The service's call watch (audio mode not `MODE_NORMAL`, read every
  250 ms: API 28 has no mode-change callback) now pauses foreground wake and ends a live conversation, and triggers
  are refused until the call ends. portal-wake's stand-down for other recording apps was not brought back.
- **"Background trigger = orange bar only; the Activity opens only when the user opens it"** stays for the main
  screen. A wake from the background still shows only the orange bar. The PiP anchor shows without the user opening
  it, and that's acceptable because it is not the app: it has no controls and shows no conversation, it covers a
  corner a little larger than the PiP minimum, it can be switched off in Settings (and dismissed where the PiP
  menu has a close; Jarvis backs off instead of fighting), and it is the only way the Portal lets a sideloaded app hear anything with another app in front.
- **portal-wake's "Android 10 is unsupported for hands-free wake — settled"** note, which said the only fix was a
  privileged `/system/priv-app` install with `CAPTURE_AUDIO_HOTWORD`, is superseded: the PiP anchor works without one
  (proven on gen1 and gen2).
- **"Two client timers only"** now names the conversation's timers. Foreground wake's capture drop retry and the
  anchor re-pin backoff (with the wait for an ask to be answered) are its only other delays, each justified where it
  is defined, plus the service's 250 ms call watch.

## Considered options

- **Keep portal-wake and the hand-off.** Its mic is silenced whatever it does, since it has no activity, so it can't
  work on current firmware.
- **A freeform window** instead of picture-in-picture. Touching the launcher hides it on gen1 (Android 9), and the
  policy silences the app at once.
- **A privileged or `/system` install.** Blocked on locked retail units (`ro.secure=1`, no `adb root` or remount).
- **An overlay window, the assistant role or forcing the `RECORD_AUDIO` app-op.** Tried on gen2 for portal-wake; none
  counts as a visible activity.
- **Keep three repos with Jarvis as the only wake consumer.** Every capture or wake change would still cross three
  repos, three CIs and two installers for a plugin model nobody uses.

## Consequences

- Don't "simplify" the anchor away: without it, any wake or conversation started with another app in front gets
  digital silence. The on-device check is `scripts/hey-jarvis-check.sh` (`silenced:0` on Jarvis's mic opens).
- A Meta update that hides PiP activities from the policy, or blocks PiP for sideloaded apps, would break hands-free
  again; the check above tells within seconds.
- On gen2 (API 29) pinning the anchor from the background relies on the `SYSTEM_ALERT_WINDOW` grant the installer
  already makes (seen working: the service pins it 0.5 s after `BOOT_COMPLETED`, from the background).
- While the Portal sleeps (dozing, or in its screen saver), the pinned anchor stays pinned but its activity stops,
  and an activity started meanwhile is paused at once, so a new anchor can't enter PiP. The Portal does not silence
  the mic for it: Meta's ProcessPolicy logs nothing at sleep, and a probe app in PiP kept hearing through doze and
  the screen saver on gen2 (prototype branch `prototype/freeform-mic-probe`). So Foreground wake is told when the
  Portal sleeps (screen off, or a dream showing). If Jarvis counted as foreground when it fell asleep, it keeps
  counting: the sleep-time stop pauses nothing, loses nothing and asks for nothing. Nothing is asked for while
  asleep, and at wake the anchor gets `ANSWER_WAIT_MS` to start again before it counts as lost. Before that fix,
  the stop read as a lost anchor, and the refused re-ask tore down the pinned one and pushed the backoff to 300 s.
  Verified on gen2 dozing and in the screen saver (ticket 11). Its display sleeps within about a minute with nobody
  in front of it.
- The hidden-API fallback can break with a firmware update that changes the activity manager's signature; the
  public API stays first, and a failed entry finishes the anchor and is reported as deaf. The `PICTURE_IN_PICTURE` app-op must stay allowed, and freeform settings must not be set.
- One persistent notification (Jarvis's resident service) instead of two, and a mic tap no longer churns against a
  second app on `VOICE_RECOGNITION`.
- Capture and wake are developed, tested and released here; `./gradlew check` runs the modules' tests.
