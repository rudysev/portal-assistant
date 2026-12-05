#!/usr/bin/env bash
#
# Tests for hey-jarvis-check.sh's verdict (`judge`): which log lines count and when it passes. No device needed.
# Usage: scripts/hey-jarvis-check-test.sh
set -euo pipefail

# shellcheck source=hey-jarvis-check.sh
. "$(dirname "${BASH_SOURCE[0]}")/hey-jarvis-check.sh"

FIX="$(mktemp -d)"
trap 'rm -rf "$FIX"' EXIT
FAILURES=0
SPOKEN_AT=1796451200000   # the utterance, device epoch ms

# Fixture writers: debug.txt lines, `logcat -v epoch` startInput lines, `dumpsys audio` recording events.
debug_line() { echo "$1 $2" >> "$FIX/debug.txt"; }
mic_open() { # epoch-seconds session silenced
  printf '         %s   772  1330 V AudioPolicyManagerCustom: %s\n' "$1" \
    "startInput(input:1438, session:$2, silenced:$3, concurrency:0)" >> "$FIX/logcat.txt"
}
# gen2 (Android 10): the audio policy logs the open without a silenced field; audio_flinger's live RecordTrack rows
# carry it in their Sil column (n = hears, s = silenced).
mic_open_gen2() { # epoch-seconds session
  printf '         %s   745   745 V AudioPolicyManagerCustom: startInput input:1182, session:%s)\n' "$1" "$2" \
    >> "$FIX/logcat.txt"
  printf '         %s   745   745 V AudioPolicyManagerCustom: startInput(1182) this is NOT a virtual device\n' "$1" \
    >> "$FIX/logcat.txt"
}
flinger_track() { # session sil
  { echo "    Active     Id Client Session Port Id  S  Flags   Format Chn mask  SRate Source   Server FrmCnt FrmRdy Sil   Latency"
    printf '       yes    287  31237    %s     540  A  0x000 00000001 00000010  16000      6 000597FE   6400   1790   %s   unavail\n' "$1" "$2"
    printf '   12-05 12:31:31.753 AT::add       (0x70427e5d00)     no    287  31237    %s     540  r1 0x000 00000001 00000010  16000      6 00000000   6400      0   n       new\n' "$1"
  } >> "$FIX/flinger.txt"
}
rec_start() { # session package
  echo "12-04 22:10:51:147 rec start uid:10500 session:$1 src:VOICE_RECOGNITION pack:$2" >> "$FIX/audio.txt"
}
reset() { : > "$FIX/debug.txt"; : > "$FIX/logcat.txt"; : > "$FIX/audio.txt"; : > "$FIX/flinger.txt"; }

expect() { # name expected-status [text the output must contain] [text it must not contain]
  local status=0
  judge "$SPOKEN_AT" "$FIX/debug.txt" "$FIX/logcat.txt" "$FIX/audio.txt" "$FIX/flinger.txt" > "$FIX/out.txt" || status=$?
  if [ "$status" -eq "$2" ] && grep -qF -- "${3:-}" "$FIX/out.txt" &&
    { [ -z "${4:-}" ] || ! grep -qF -- "$4" "$FIX/out.txt"; }; then echo "ok   $1"
  else echo "FAIL $1 (exit $status, wanted $2)"; sed 's/^/     | /' "$FIX/out.txt"; FAILURES=$((FAILURES + 1)); fi
}

reset
debug_line 1796451201005 "AssistantService START (trigger=wake:jarvis) → conversation"
rec_start 1500 com.portal.assistant
mic_open 1796451201.300 1500 0
expect "passes when Jarvis starts on the wake and its mic opens unsilenced" 0
expect "prints the wake line as evidence" 0 "1796451201005 AssistantService START (trigger=wake:jarvis)"
expect "prints the mic open as evidence" 0 "session:1500, silenced:0"

reset
debug_line 1796451201000 "WAKE received (id=jarvis) → starting AssistantService" # an old portal-wake hand-off
debug_line 1796451201005 "AssistantService START (trigger=wake:jarvis) → conversation"
rec_start 1500 com.portal.assistant
mic_open 1796451201.300 1500 0
expect "prints only Jarvis's own wake START from the debug log" 0 "START (trigger=wake:jarvis)" "WAKE received"

reset
debug_line 1796451100000 "AssistantService START (trigger=wake:jarvis) → conversation"
rec_start 1400 com.portal.assistant
mic_open 1796451100.300 1400 0
expect "fails on a pass left over from an earlier run" 1

reset
debug_line 1796451201005 "AssistantService START (trigger=wake:jarvis) → conversation"
rec_start 1490 com.portal.wake
rec_start 1500 com.portal.assistant
mic_open 1796451200.500 1490 0
mic_open 1796451201.300 1500 1
expect "fails when Jarvis's mic opens silenced, whatever other apps got" 1
expect "leaves other apps' mic opens out of the evidence" 1 "session:1500, silenced:1"

reset
rec_start 1490 com.portal.wake
mic_open 1796451200.500 1490 1
expect "fails when Jarvis never starts (wake not heard)" 1

reset
debug_line 1796451201005 "AssistantService START (trigger=tap) → conversation"
rec_start 1500 com.portal.assistant
mic_open 1796451201.300 1500 0
expect "fails when the conversation came from a tap, not the wake" 1

reset
debug_line 1796451201005 "AssistantService START (trigger=wake:jarvis) → conversation"
expect "fails when Jarvis starts but its mic never opens" 1

reset
debug_line 1796451201005 "AssistantService START (trigger=wake:jarvis) → conversation"
rec_start 1841 com.portal.assistant
mic_open_gen2 1796451201.300 1841
flinger_track 1841 n
expect "gen2: passes when audio_flinger shows Jarvis's open track hearing (Sil n)" 0 "session:1841) [Sil n]"
expect "gen2: leaves the policy's other startInput lines out of the evidence" 0 "" "NOT a virtual device"

reset
debug_line 1796451201005 "AssistantService START (trigger=wake:jarvis) → conversation"
rec_start 1841 com.portal.assistant
mic_open_gen2 1796451201.300 1841
flinger_track 1841 s
expect "gen2: fails when audio_flinger shows Jarvis's open track silenced (Sil s)" 1 "session:1841) [Sil s]"

reset
debug_line 1796451201005 "AssistantService START (trigger=wake:jarvis) → conversation"
rec_start 1841 com.portal.assistant
mic_open_gen2 1796451201.300 1841
expect "gen2: fails when no open's silence is known yet (its track is gone)" 1 "session:1841) [Sil ?]"

reset
debug_line 1796451201005 "AssistantService START (trigger=wake:jarvis) → conversation"
rec_start 1833 com.portal.assistant
rec_start 1841 com.portal.assistant
mic_open_gen2 1796451201.100 1833
mic_open_gen2 1796451201.300 1841
flinger_track 1841 n
expect "gen2: passes when a closed open is unknown and the live one hears" 0 "session:1833) [Sil ?]"

reset
debug_line 1796451201005 "AssistantService START (trigger=wake:jarvis) → conversation"
echo "12-05 12:33:24:536 rec update riid:1903 uid:10191 session:1865 src:VOICE_RECOGNITION pack:com.portal.assistant" \
  >> "$FIX/audio.txt"
mic_open_gen2 1796451201.300 1865
flinger_track 1865 n
expect "gen2: attributes a session that dumpsys audio logs as a rec update" 0 "session:1865) [Sil n]"

# Preflight, through the command itself with a stand-in adb: it must stop before speaking.
expect_preflight() { # name stub-body message
  printf '#!/usr/bin/env bash\n%s\n' "$2" > "$FIX/adb"; chmod +x "$FIX/adb"
  local status=0
  ADB="$FIX/adb" "$(dirname "${BASH_SOURCE[0]}")/hey-jarvis-check.sh" > "$FIX/out.txt" 2>&1 || status=$?
  if [ "$status" -ne 0 ] && grep -qF -- "$3" "$FIX/out.txt"; then echo "ok   $1"
  else echo "FAIL $1 (exit $status)"; sed 's/^/     | /' "$FIX/out.txt"; FAILURES=$((FAILURES + 1)); fi
}
expect_preflight "fails clearly when no device is attached" 'echo "error: no devices/emulators found" >&2; exit 1' \
  "No device attached"
expect_preflight "fails clearly when Jarvis isn't installed" \
  'case "$*" in get-state) echo device ;; *"pm list packages"*) echo package:com.portal.wake ;; esac' \
  "com.portal.assistant is not installed"

[ "$FAILURES" -eq 0 ] || { echo "$FAILURES test(s) failed"; exit 1; }
echo "all passed"
