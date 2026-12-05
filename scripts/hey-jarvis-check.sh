#!/usr/bin/env bash
#
# Device acceptance for hands-free: does "hey jarvis", spoken from this Mac, start Jarvis with an unsilenced mic?
# Sets the Mac's output volume to 60% (about a person next to a Portal+ gen1), speaks "hey jarvis" with `say`, then
# over adb requires, in entries newer than the utterance only:
#   - `START (trigger=wake:jarvis)` in Jarvis's debug log (any `WAKE received` hand-off line is shown too), and
#   - at least one Jarvis mic open in the audio policy log (logcat `startInput(… silenced:N …)`, matched to
#     Jarvis by session through `dumpsys audio`'s recording events), every one `silenced:0`.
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
# event log in `dumpsys audio` attributes to $PKG.
mic_opens_since() { # since-ms logcat dumpsys-audio
  local sessions
  sessions="$(grep "rec start .* pack:$PKG\$" "$3" | sed -E 's/.* session:([0-9]+) .*/\1/' | tr '\n' ' ')"
  awk -v since="$1" -v sessions=" $sessions" '
    /startInput\(input:[0-9]+, session:[0-9]+, silenced:/ && $1 * 1000 > since {
      match($0, /session:[0-9]+/)
      if (index(sessions, " " substr($0, RSTART + 8, RLENGTH - 8) " ")) print
    }' "$2"
}

judge() { # since-ms debug-log logcat dumpsys-audio
  local starts opens ok=0
  starts="$(debug_since "$1" "$2" | grep -e 'WAKE received' -e 'START (trigger=wake:jarvis)' || true)"
  opens="$(mic_opens_since "$1" "$3" "$4")"
  grep -q 'START (trigger=wake:jarvis)' <<< "$starts" || ok=1
  [ -n "$opens" ] || ok=1
  ! grep -q 'silenced:[1-9]' <<< "$opens" || ok=1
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

# Pulls the three logs into $1 and judges them against since-ms $2.
collect_and_judge() {
  adb_ shell "cat $DEBUG_LOG" > "$1/debug.txt" 2>/dev/null || : > "$1/debug.txt"
  adb_ shell "logcat -d -v epoch | grep 'startInput(input:'" > "$1/logcat.txt" || true
  adb_ shell dumpsys audio > "$1/audio.txt" || true
  judge "$2" "$1/debug.txt" "$1/logcat.txt" "$1/audio.txt"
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
