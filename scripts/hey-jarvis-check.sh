#!/usr/bin/env bash
#
# Device acceptance for hands-free: does "hey jarvis", spoken from this Mac, start Jarvis with an unsilenced mic?
# Sets the Mac's output volume to 60% (about a person next to a Portal+ gen1), speaks "hey jarvis" with `say`, then
# over adb requires, in entries newer than the utterance only:
#   - `START (trigger=wake:jarvis)` in Jarvis's debug log (Jarvis's own wake detector started the conversation), and
#   - at least one Jarvis mic open in the audio policy log (logcat `startInput`, matched to Jarvis by session
#     through `dumpsys audio`'s recording events) that hears, and none silenced. gen1 (Android 9) logs the state in
#     the open itself (`silenced:0`); gen2 (Android 10) doesn't, so an open there is judged by its live track's Sil
#     column in `dumpsys media.audio_flinger` (`n` hears, `s` silenced, `?` when the track has already closed).
#     On gen2 a background open reads `s` at once; a track opened in the foreground flips to `s` only 4-7 s after the
#     app loses the foreground, so a short-lived `n` alone is weaker than the wake START (silence can't decode).
# Prints PASS/FAIL with the evidence lines; exits 0 on PASS, 1 on FAIL, 2 when it can't run.
# Read-only on the device: installs nothing, changes no setting.
#
# Usage: scripts/hey-jarvis-check.sh [case label]      e.g. scripts/hey-jarvis-check.sh "after reboot"
# Env:   ADB (default: adb), WAIT_SECS (how long to wait for the evidence, default 12)
# Tests: scripts/hey-jarvis-check-test.sh
set -euo pipefail

PKG="com.portal.assistant"
DEBUG_LOG="/sdcard/Android/data/$PKG/files/debug.txt"

# Debug-log lines (epoch-ms prefix) newer than since-ms.
debug_since() { awk -v since="$1" '$1 > since' "$2"; }

# Jarvis's mic opens newer than since-ms: `logcat -v epoch` startInput lines whose session the recording
# event log in `dumpsys audio` attributes to $PKG (gen2 logs some starts as `rec update`). gen1 writes `startInput(input:N, session:S, silenced:X, …`,
# gen2 `startInput input:N, session:S)`; a gen2 open gets its live track's Sil state appended (see sil_of).
mic_opens_since() { # since-ms logcat dumpsys-audio dumpsys-audio-flinger
  local sessions
  sessions="$(grep -E "rec (start|update) .* pack:$PKG\$" "$3" | sed -E 's/.* session:([0-9]+) .*/\1/' | tr '\n' ' ')"
  awk -v since="$1" -v sessions=" $sessions" -v sils="$(sil_of "${4:-/dev/null}" | tr '\n' ' ')" '
    BEGIN { n = split(sils, f, " "); for (i = 1; i < n; i += 2) sil[f[i]] = f[i + 1] }
    /startInput[( ]input:[0-9]+, session:[0-9]+/ && $1 * 1000 > since {
      match($0, /session:[0-9]+/)
      session = substr($0, RSTART + 8, RLENGTH - 8)
      if (!index(sessions, " " session " ")) next
      if ($0 ~ /silenced:/) print
      else print $0 " [Sil " (session in sil ? sil[session] : "?") "]"
    }' "$2"
}

# "session sil" for each RecordTrack row in `dumpsys media.audio_flinger` (Android 10's columns: Active Id Client
# Session … FrmRdy Sil Latency). Only the table rows, which start with yes/no; the thread's local log repeats the
# columns behind a timestamp.
sil_of() { awk '/^ +(yes|no) +[0-9]+ +[0-9]+ +[0-9]+ / { print $4, $(NF - 1) }' "$1"; }

judge() { # since-ms debug-log logcat dumpsys-audio [dumpsys-audio-flinger]
  local starts opens ok=0
  starts="$(debug_since "$1" "$2" | grep -F 'START (trigger=wake:jarvis)' || true)"
  opens="$(mic_opens_since "$1" "$3" "$4" "${5:-}")"
  [ -n "$starts" ] || ok=1
  grep -qE 'silenced:0|\[Sil n\]' <<< "$opens" || ok=1
  ! grep -qE 'silenced:[1-9]|\[Sil s\]' <<< "$opens" || ok=1
  if [ "$ok" -eq 0 ]; then echo PASS; else echo FAIL; fi
  echo "-- wake in debug log:"; echo "${starts:-   (none)}"
  echo "-- $PKG mic opens in audio policy log:"; echo "${opens:-   (none)}"
  return "$ok"
}

adb_() { ${ADB:-adb} "$@"; }

preflight() {
  [ "$(adb_ get-state 2>/dev/null)" = "device" ] ||
    { echo "No device attached (adb get-state): connect the Portal and enable ADB." >&2; exit 2; }
  grep -qx "package:$PKG" <<< "$(adb_ shell pm list packages "$PKG" | tr -d '\r')" ||
    { echo "$PKG is not installed on the device: run ./setup.sh first." >&2; exit 2; }
  if ! command -v say >/dev/null 2>&1 || ! command -v osascript >/dev/null 2>&1; then
    echo "Needs macOS (say, osascript) to speak the wake word." >&2; exit 2
  fi
}

# Pulls the four logs into $1 and judges them against since-ms $2.
collect_and_judge() {
  adb_ shell "cat $DEBUG_LOG" > "$1/debug.txt" 2>/dev/null || : > "$1/debug.txt"
  adb_ shell "logcat -d -v epoch | grep -E 'startInput[( ]input:'" > "$1/logcat.txt" || true
  adb_ shell dumpsys audio > "$1/audio.txt" || true
  adb_ shell dumpsys media.audio_flinger > "$1/flinger.txt" || true
  judge "$2" "$1/debug.txt" "$1/logcat.txt" "$1/audio.txt" "$1/flinger.txt"
}

main() {
  local label="${1:-}" work since deadline status
  preflight
  work="$(mktemp -d)"
  # shellcheck disable=SC2064 # expand now: $work is local and gone by the time the EXIT trap runs
  trap "rm -rf '$work'" EXIT
  echo "== hey jarvis check${label:+: $label} ($(date '+%Y-%m-%d %H:%M:%S'))"
  osascript -e 'set volume output volume 60'
  since="$(adb_ shell 'date +%s%3N' | tr -d '\r')"
  say "hey jarvis"
  deadline=$((SECONDS + ${WAIT_SECS:-12}))
  while :; do
    status=0
    collect_and_judge "$work" "$since" > "$work/verdict.txt" || status=$?
    [ "$status" -ne 0 ] && [ "$SECONDS" -lt "$deadline" ] || break
    sleep 1
  done
  cat "$work/verdict.txt"
  return "$status"
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then main "$@"; fi
