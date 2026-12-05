#!/usr/bin/env bash
#
# Shared hands-free provisioning for Jarvis (portal-assistant): what the Portal needs so "hey jarvis" works when
# setup finishes. Sourced by BOTH the dev tool (../setup.sh, via hzdb) and the shipped installer (./install.sh, via
# raw adb). The Windows port (install.ps1) mirrors these functions by hand; keep the two in lockstep.
#
#   remove_portal_wake  uninstall the old wake app when it's there (Jarvis is the only app on the mic now)
#   disable_hey_alexa   turn off Meta's "Hey Alexa" detector when it's installed (call after remove_portal_wake)
#   restore_hey_alexa   on uninstall, turn it back on only if this installer turned it off
#   report_anchor       after the standby broadcast, wait for the PiP anchor and say whether hands-free is on
#   hey_alexa_state, anchor_state  one-line states for --status
#
# A sourcing script must, before calling these, provide:
#   - $PKG, $PORTAL_WAKE_PKG, $MILLENNIUM_PKG, $HEY_ALEXA_MARKER (from config.env)
#   - adb_x()  — run an adb command on the target device
# It MAY also define step/ok/warn for styled output; plain fallbacks are used otherwise.

declare -f step >/dev/null 2>&1 || step() { printf '==> %s\n' "$1"; }
declare -f ok   >/dev/null 2>&1 || ok()   { printf '  %s\n' "$1"; }
declare -f warn >/dev/null 2>&1 || warn() { printf '  ! %s\n' "$1"; }

# Device output is read whole, then matched: setup.sh runs under `set -eo pipefail`, where `adb ... | grep -q` can
# fail when grep stops reading early and adb gets SIGPIPE.
dev_out() { adb_x shell "$1" 2>/dev/null | tr -d '\r' || true; }

# True when $1 is installed, enabled or not (`pm path` also finds a disabled package).
pkg_installed() { case "$(dev_out "pm path $1")" in *package:*) return 0 ;; esac; return 1; }

# Jarvis listens for "hey jarvis" itself now. portal-wake would hold the same mic, so it goes. Silent when absent.
remove_portal_wake() {
  PORTAL_WAKE_REMOVED=0
  pkg_installed "$PORTAL_WAKE_PKG" || return 0
  step "Removing portal-wake (Jarvis now listens for \"hey jarvis\" itself)"
  adb_x shell "am force-stop $PORTAL_WAKE_PKG" >/dev/null 2>&1 || true
  local out; out="$(adb_x uninstall "$PORTAL_WAKE_PKG" 2>&1 || true)"
  if case "$out" in *Success*) true ;; *) false ;; esac; then
    PORTAL_WAKE_REMOVED=1
    ok "Removed portal-wake ($PORTAL_WAKE_PKG)"
  else
    warn "Couldn't remove portal-wake — uninstall it from the Portal's app settings, or it will fight Jarvis for the mic."
  fi
}

# Meta's native "Hey Alexa" detector (gen1) holds the one handset mic with an always-on listener, so it's disabled
# when it's installed. HEY_ALEXA_MARKER records that this installer disabled it, so the uninstaller re-enables only
# what it turned off. Found already disabled: if portal-wake was just removed, its installer did that and we take it
# over (marker); otherwise someone else did, and we leave it as it is.
hey_alexa_marked() { [ "$(dev_out "[ -f $HEY_ALEXA_MARKER ] && echo yes")" = "yes" ]; }
hey_alexa_disabled() {
  printf '%s\n' "$(dev_out "pm list packages -d $MILLENNIUM_PKG")" | grep -qx "package:$MILLENNIUM_PKG"
}
mark_hey_alexa() { adb_x shell "touch $HEY_ALEXA_MARKER" >/dev/null 2>&1 || true; }

disable_hey_alexa() {
  pkg_installed "$MILLENNIUM_PKG" || return 0
  step "Freeing the microphone (turning off Meta's \"Hey Alexa\" detector)"
  if hey_alexa_disabled; then
    [ "${PORTAL_WAKE_REMOVED:-0}" = 1 ] && mark_hey_alexa
    ok "\"Hey Alexa\" detector already off"
  elif adb_x shell "pm disable-user --user 0 $MILLENNIUM_PKG" >/dev/null 2>&1 && hey_alexa_disabled; then
    mark_hey_alexa
    ok "Turned off the \"Hey Alexa\" detector ($MILLENNIUM_PKG); uninstalling Jarvis turns it back on"
  else
    warn "Couldn't turn off $MILLENNIUM_PKG — \"hey jarvis\" may miss while Meta's \"Hey Alexa\" detector holds the mic."
  fi
}

# Uninstall: re-enable the detector only if this installer (or portal-wake's, taken over) disabled it.
restore_hey_alexa() {
  hey_alexa_marked || return 0
  step "Turning Meta's \"Hey Alexa\" detector back on"
  adb_x shell "pm enable $MILLENNIUM_PKG" >/dev/null 2>&1 || true
  if ! hey_alexa_disabled; then
    adb_x shell "rm -f $HEY_ALEXA_MARKER" >/dev/null 2>&1 || true
    ok "Re-enabled $MILLENNIUM_PKG"
  else
    warn "Couldn't re-enable $MILLENNIUM_PKG — turn it back on from the Portal's app settings."
  fi
}

# True when the PiP anchor is in the pinned stack: one of its records (indented four or more spaces) inside a
# "  Stack #N: ... mode=pinned" section of `dumpsys activity activities`. A record anywhere else (a fullscreen stack,
# e.g. finishing after a failed PiP entry) isn't a pinned anchor, nor is the two-space "ResumedActivity:" trailer.
# A section ends at the next stack or at a line indented less than two spaces.
ANCHOR_ACTIVITY="${ANCHOR_ACTIVITY:-PipAnchorActivity}"
anchor_pinned() {
  dev_out "dumpsys activity activities" | awk -v anchor="$PKG/.$ANCHOR_ACTIVITY" '
    /^ *Stack #[0-9]+:/ { pinned = ($0 ~ /mode=pinned/); next }
    /^[^ ]/ || /^ [^ ]/ { pinned = 0 }
    pinned && /^    / && index($0, anchor) { found = 1 }
    END { exit !found }'
}

# After the standby broadcast: the service comes up to standby and pins the PiP anchor (Jarvis's corner window, which
# keeps it counted as foreground so the Portal lets its mic hear). Waits up to ANCHOR_WAIT_SECONDS for the anchor to
# be pinned. 0 = pinned.
await_anchor() {
  local i=0 wait="${ANCHOR_WAIT_SECONDS:-15}"
  while [ "$i" -lt "$wait" ]; do
    anchor_pinned && return 0
    sleep 1; i=$((i + 1))
  done
  return 1
}

report_anchor() {
  if await_anchor; then
    ok "Hands-free on: Jarvis's corner window (the anchor) is pinned, so \"hey jarvis\" works from any screen"
  else
    warn "Jarvis's corner window hasn't shown yet; \"hey jarvis\" works once it's pinned. If it doesn't appear, open"
    warn "Jarvis once, and check that hands-free is on in Jarvis > Settings."
  fi
}

# --status lines.
hey_alexa_state() {
  if ! pkg_installed "$MILLENNIUM_PKG"; then echo "not on this Portal"
  elif ! hey_alexa_disabled; then echo "on"
  elif hey_alexa_marked; then echo "off (turned off by Jarvis; uninstalling Jarvis turns it back on)"
  else echo "off"; fi
}
anchor_state() {
  if ANCHOR_WAIT_SECONDS=1 await_anchor; then echo "on (Jarvis's corner window is pinned)"
  else echo "off (Jarvis's corner window isn't showing; open Jarvis once, or check Jarvis > Settings)"; fi
}
