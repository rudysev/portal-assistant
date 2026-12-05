#!/usr/bin/env bash
#
# Tests for the one-click installer (provisioning/install.sh and its Windows mirror install.ps1) against a stand-in
# adb that keeps a fake Portal's state in files: which packages are installed or disabled, and the installer's
# marker. No device needed, and a real Portal stays untouched (the stand-in is first on PATH and the installer runs
# from a copy without platform-tools/). install.ps1 runs too when pwsh is installed.
# Usage: scripts/installer-test.sh
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
FIX="$(mktemp -d)"
trap '[ -n "${KEEP:-}" ] || rm -rf "$FIX"' EXIT
FAILURES=0

mkdir -p "$FIX/bin" "$FIX/prov"
cp "$ROOT"/provisioning/{install.sh,install.ps1,keyprov.sh,handsfree.sh,config.env} "$FIX/prov/"
touch "$FIX/jarvis.apk"

# The stand-in adb. The device: $DEV/packages and $DEV/disabled (one package per line), $DEV/marker (the installer's
# "we turned Hey Alexa off" file), $DEV/standby (the standby broadcast arrived: the anchor is pinned, unless
# $DEV/no-anchor, or $DEV/unpinned-anchor: its record is only in a fullscreen stack, e.g. finishing after a failed
# PiP entry). $DEV/log has every call. Both installers pass device commands either as one string or as words; "$*" covers both.
cat > "$FIX/bin/adb" <<'EOF'
#!/usr/bin/env bash
D="$FAKE_DEVICE"; echo "$*" >> "$D/log"
has() { grep -qxF "$1" "$D/$2" 2>/dev/null; }
drop() { grep -vxF "$1" "$D/$2" > "$D/tmp" 2>/dev/null || true; mv "$D/tmp" "$D/$2"; }
all="$*"; last="${all##* }"
case "$*" in
  start-server) ;;
  devices) printf 'List of devices attached\nFAKE01\tdevice\n\n' ;;
  *getprop*) echo "Portal+" ;;
  "install "*) has com.portal.assistant packages || echo com.portal.assistant >> "$D/packages"; echo Success ;;
  "uninstall "*) has "$last" packages || { echo "Failure [DELETE_FAILED_INTERNAL_ERROR]"; exit 1; }
                 drop "$last" packages; drop "$last" disabled; echo Success ;;
  *"pm path "*) has "$last" packages && echo "package:/data/app/$last/base.apk" || exit 1 ;;
  *"pm list packages -d "*) has "$last" disabled && echo "package:$last"; true ;;
  *"pm list packages "*) has "$last" packages && echo "package:$last"; true ;;
  *"pm disable-user "*) has "$last" packages || exit 1; has "$last" disabled || echo "$last" >> "$D/disabled"
                        echo "Package $last new state: disabled-user" ;;
  *"pm enable "*) drop "$last" disabled; echo "Package $last new state: enabled" ;;
  *hey-alexa*"&& echo yes"*) [ -f "$D/marker" ] && echo yes; true ;;
  *"touch "*hey-alexa*) touch "$D/marker" ;;
  *"rm "*hey-alexa*) rm -f "$D/marker" ;;
  *"&& echo yes"*) echo yes ;;   # a Gemini / Search key is already on the device: no prompts
  *"am broadcast"*STANDBY*) touch "$D/standby" ;;
  *"dumpsys activity activities"*) # the layout of a gen1's dump, trimmed
    record="ActivityRecord{4e1 u0 com.portal.assistant/.PipAnchorActivity t12}"
    stack() { printf '\n  Stack #%s: type=standard mode=%s\n  isSleeping=false\n  mBounds=Rect(0, 0 - 0, 0)\n' "$1" "$2"
              printf '    Task id #12\n    * TaskRecord{9a2 #12 A=com.portal.assistant.pipanchor}\n'
              printf '      * Hist #0: %s\n\n    Running activities (most recent first):\n' "$record"; }
    echo "Display #0 (activities from top to bottom):"
    if [ -f "$D/standby" ] && [ ! -f "$D/no-anchor" ] && [ ! -f "$D/unpinned-anchor" ]; then stack 5 pinned; fi
    if [ -f "$D/unpinned-anchor" ]; then stack 5 pinned | sed '/Task id/,$d'; fi # an empty pinned stack
    printf '\n  Stack #0: type=home mode=fullscreen\n  isSleeping=false\n'
    printf '      * Hist #0: ActivityRecord{1c u0 com.immortal.launcher/.HomeActivity t3}\n'
    if [ -f "$D/standby" ] && [ -f "$D/unpinned-anchor" ]; then stack 3 fullscreen; fi
    printf '\n  ResumedActivity: %s\n' "$record" # the trailer after the last stack
    echo "  mFocusedStack=ActivityStack{137 stackId=0 type=home mode=fullscreen visible=true}"
    echo "   mPinnedStack=ActivityStack{927 stackId=5 type=standard mode=pinned visible=true}" ;;
esac
exit 0
EOF
chmod +x "$FIX/bin/adb"

# setup.sh reaches the device through hzdb (`npx -y @meta-quest/hzdb adb ...` / `app install|launch`): forward it.
cat > "$FIX/bin/npx" <<'EOF'
#!/usr/bin/env bash
[ "$1 $2" = "-y @meta-quest/hzdb" ] || exit 1
shift 2
case "$1 $2" in
  "app install") shift 2; exec adb install "$@" ;;
  "app launch") exec adb shell "am start -n $3/.MainActivity" ;;
  adb*) shift; exec adb "$@" ;;
esac
EOF
chmod +x "$FIX/bin/npx"
# setup.sh installs the debug build from the directory it runs in.
mkdir -p "$FIX/repo/app/build/outputs/apk/debug"
touch "$FIX/repo/app/build/outputs/apk/debug/app-debug.apk"
cp "$ROOT/setup.sh" "$FIX/repo/"
ln -s "$FIX/prov" "$FIX/repo/provisioning"

# A fresh fake Portal: device <packages...>; then `disabled <pkg>` / `anchor_never_shows` / `anchor_not_pinned` for
# its state.
device() { rm -rf "${FIX:?}/dev"; mkdir "$FIX/dev"; : > "$FIX/dev/disabled"; : > "$FIX/dev/packages"
           for p in "$@"; do echo "$p" >> "$FIX/dev/packages"; done; }
disabled() { echo "$1" >> "$FIX/dev/disabled"; }
anchor_never_shows() { touch "$FIX/dev/no-anchor"; }
anchor_not_pinned() { touch "$FIX/dev/unpinned-anchor"; }

# Runs one installer action (install / uninstall / status) with the shell ($SHELL_UNDER_TEST=sh) or Windows (=ps1)
# installer, or the dev tool setup.sh (=setup, install only). Output in $FIX/out.txt.
run() {
  local -a args
  case "$SHELL_UNDER_TEST:$1" in
    sh:install) args=(bash "$FIX/prov/install.sh" --local "$FIX/jarvis.apk") ;;
    sh:uninstall) args=(bash "$FIX/prov/install.sh" --uninstall) ;;
    sh:status) args=(bash "$FIX/prov/install.sh" --status) ;;
    setup:install) args=(./setup.sh) ;;
    ps1:install) args=(pwsh -NoProfile -File "$FIX/prov/install.ps1" -Local -Apk "$FIX/jarvis.apk") ;;
    ps1:uninstall) args=(pwsh -NoProfile -File "$FIX/prov/install.ps1" -Uninstall) ;;
    ps1:status) args=(pwsh -NoProfile -File "$FIX/prov/install.ps1" -Status) ;;
  esac
  : > "$FIX/dev/log"
  cd "$FIX/repo"   # setup.sh installs the debug build relative to where it runs; the installers don't care
  PATH="$FIX/bin:$PATH" FAKE_DEVICE="$FIX/dev" ANCHOR_WAIT_SECONDS=1 "${args[@]}" > "$FIX/out.txt" 2>&1 \
    || { echo "     (exited $?)" >> "$FIX/out.txt"; }
}

check() { # name, then a condition to evaluate
  local name="$1"; shift
  if eval "$*"; then echo "ok   [$SHELL_UNDER_TEST] $name"
  else echo "FAIL [$SHELL_UNDER_TEST] $name  ($*)"; sed 's/^/     | /' "$FIX/out.txt"; FAILURES=$((FAILURES + 1)); fi
}
said() { grep -qiF -- "$1" "$FIX/out.txt"; }
called() { grep -qF -- "$1" "$FIX/dev/log"; }
on_device() { grep -qxF "$1" "$FIX/dev/packages"; }
last_call_line() { grep -nF -- "$1" "$FIX/dev/log" | tail -1 | cut -d: -f1; }
standby_after_launch() { [ "$(last_call_line "am broadcast")" -gt "$(last_call_line "am start")" ]; }
is_disabled() { grep -qxF "$1" "$FIX/dev/disabled"; }

suite() {
  device com.portal.wake
  run install
  check "install removes portal-wake when it's there" '! on_device com.portal.wake'
  check "and says so" 'said "Removed portal-wake"'

  device
  run install
  check "install doesn't try to remove portal-wake when it isn't there" '! called "uninstall com.portal.wake"'
  check "and never mentions it" '! said "portal-wake"'
  check "and still finishes" 'said "Done"'

  device com.millennium
  run install
  check "install disables Meta's Hey Alexa detector when it's there" 'is_disabled com.millennium'
  check "and says so" 'said "Hey Alexa"'
  run uninstall
  check "uninstall turns the detector it disabled back on" '! is_disabled com.millennium'
  check "and removes Jarvis" '! on_device com.portal.assistant'

  device com.millennium com.portal.assistant; disabled com.millennium
  run install
  run uninstall
  check "uninstall leaves a detector someone else disabled off" 'is_disabled com.millennium'
  check "and never mentions portal-wake" '! said "portal-wake"'

  device com.millennium com.portal.wake; disabled com.millennium
  run install
  check "install keeps the detector portal-wake disabled off" 'is_disabled com.millennium'
  run uninstall
  check "and takes it over: uninstall turns it back on" '! is_disabled com.millennium'

  device com.millennium
  run install
  run install
  run uninstall
  check "a re-install still lets uninstall turn the detector back on" '! is_disabled com.millennium'

  device
  run install
  check "install grants draw-over-apps (gen2 pins the anchor from the background with it)" \
    'called "appops set com.portal.assistant SYSTEM_ALERT_WINDOW allow"'
  check "install ends by bringing the service up to standby" \
    'standby_after_launch'
  check "and reports hands-free on once the anchor is pinned" 'said "Hands-free on"'
  check "install writes no settings (no freeform window)" '! called "settings put"'
  check "and leaves the picture-in-picture app-op alone" '! called PICTURE_IN_PICTURE'

  device; anchor_never_shows
  run install
  check "install warns when the anchor doesn't show" 'said "corner window"'
  check "and still finishes" 'said "Done"'

  device; anchor_not_pinned
  run install
  check "install doesn't count an anchor record outside the pinned stack" '! said "Hands-free on"'
  run status
  check "and neither does status" 'said "Hands-free: off"'

  device com.millennium com.portal.assistant
  run status
  check "status shows the Hey Alexa detector's state" 'said "Hey Alexa detector: on"'
  run install
  run status
  check "and that Jarvis turned it off" 'said "Hey Alexa detector: off (turned off by Jarvis"'
  check "and whether the anchor is pinned" 'said "Hands-free: on"'
  check "and never mentions portal-wake" '! said "portal-wake"'

  device com.portal.assistant
  run status
  check "status says when the anchor isn't pinned" 'said "Hands-free: off"'

  device
  run install
  check "install doesn't touch a detector that isn't there" '! called "disable-user"'
  run uninstall
  check "and neither does uninstall" '! called "pm enable"'
}

SHELL_UNDER_TEST="sh" suite

# The dev tool shares handsfree.sh with install.sh; check it calls it, end to end.
SHELL_UNDER_TEST=setup
device com.portal.wake com.millennium
run install
check "setup removes portal-wake" '! on_device com.portal.wake'
check "setup disables the Hey Alexa detector" 'is_disabled com.millennium'
check "setup ends in standby with the anchor pinned" 'said "Hands-free on"'
check "setup writes no settings (no freeform window)" '! called "settings put"'
if command -v pwsh >/dev/null 2>&1; then SHELL_UNDER_TEST=ps1 suite; else echo "skip [ps1] (pwsh not installed)"; fi

[ "$FAILURES" -eq 0 ] || { echo "$FAILURES test(s) failed"; exit 1; }
echo "all passed"
