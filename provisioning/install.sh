#!/usr/bin/env bash
#
# Jarvis (portal-assistant) one-click installer for the Meta Portal (macOS / Linux).
#
# Finds (or downloads) Android's adb, waits for a connected Portal, then installs Jarvis,
# removes the old portal-wake app and turns off Meta's "Hey Alexa" detector when they're there
# (both hold the one microphone), grants its permissions, walks you through adding your free
# Google Gemini API key (and an optional free Search key), and starts the background service in
# standby, which pins Jarvis's corner window so "hey jarvis" works at once. No Android SDK, no
# build tools, no Node — just this script and a USB-C cable.
#
# Usage:
#   ./install.sh             install Jarvis on the connected Portal (downloads the latest release)
#   ./install.sh --local     install a locally built APK (the repo's debug build; pass a path to override)
#   ./install.sh --key [KEY] (re)enter the Gemini API key on an already-installed Jarvis; with no KEY it
#                            asks, then offers the optional Search key too
#   ./install.sh --search-key [KEY]  (re)enter only the optional Search key (Web search on Gemini 4)
#   ./install.sh --uninstall remove Jarvis from the Portal (and turn Meta's "Hey Alexa" back on if we turned it off)
#   ./install.sh --status    show whether it's installed, which keys are set, and hands-free state

set -u
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SELF="$SCRIPT_DIR/$(basename "${BASH_SOURCE[0]}")"   # absolute path to this script — survives the cd below (for --help)
cd "$SCRIPT_DIR" || exit 1

# ----- pretty output ---------------------------------------------------------
if [ -t 1 ]; then B=$'\033[1m'; G=$'\033[32m'; Y=$'\033[33m'; R=$'\033[31m'; D=$'\033[2m'; N=$'\033[0m'; else B=; G=; Y=; R=; D=; N=; fi
step() { printf "%s==>%s %s\n" "$B" "$N" "$1"; }
ok()   { printf "  %s✓%s %s\n" "$G" "$N" "$1"; }
warn() { printf "  %s!%s %s\n" "$Y" "$N" "$1"; }
die()  { printf "%sERROR:%s %s\n" "$R" "$N" "$1" >&2; exit 1; }

# ----- load config -----------------------------------------------------------
[ -f config.env ] || die "config.env not found next to this script."
set -a; . ./config.env; set +a

# Local-install support (--local): the repo's standard debug build output, used when
# installing a build instead of downloading a release. Override with --local <apk>.
DEFAULT_BUILD_APK="$SCRIPT_DIR/../app/build/outputs/apk/debug/app-debug.apk"
LOCAL_APK=""

# ----- resolve adb (bundled -> PATH -> download) -----------------------------
resolve_adb() {
  if [ -x "$SCRIPT_DIR/platform-tools/adb" ]; then ADB="$SCRIPT_DIR/platform-tools/adb"; return; fi
  if command -v adb >/dev/null 2>&1; then ADB="$(command -v adb)"; return; fi
  step "Android platform-tools (adb) not found — downloading the official package from Google"
  local os zip url
  case "$(uname -s)" in
    Darwin) os=darwin ;;
    Linux)  os=linux ;;
    *) die "Unsupported OS for auto-download. Install Android platform-tools and re-run." ;;
  esac
  url="https://dl.google.com/android/repository/platform-tools-latest-${os}.zip"
  zip="$SCRIPT_DIR/platform-tools.zip"
  curl -fL "$url" -o "$zip" || die "Download failed. Check your internet connection."
  unzip -oq "$zip" -d "$SCRIPT_DIR" || die "Could not unzip platform-tools."
  rm -f "$zip"
  [ -x "$SCRIPT_DIR/platform-tools/adb" ] || die "adb missing after download."
  ADB="$SCRIPT_DIR/platform-tools/adb"
  ok "platform-tools installed locally"
}
a() { "$ADB" "$@"; }

# ----- wait for an authorized device -----------------------------------------
wait_for_device() {
  step "Looking for your Portal"
  a start-server >/dev/null 2>&1
  local printed_plug=0 printed_auth=0
  while true; do
    local raw devs n state line
    raw="$(a devices)"   # query adb once per poll, then parse it for both the serial list and the state line
    devs="$(printf "%s\n" "$raw" | awk 'NR>1 && $2=="device"{print $1}')"
    n="$(printf "%s" "$devs" | grep -c . || true)"
    if [ "$n" -gt 1 ] && [ -z "${ANDROID_SERIAL:-}" ]; then
      die "More than one device is connected. Unplug the others (or set ANDROID_SERIAL=<serial>) and re-run."
    elif [ "$n" = 1 ]; then
      ANDROID_SERIAL="$devs"; export ANDROID_SERIAL; state="device"
    else
      line="$(printf "%s\n" "$raw" | awk 'NR>1 && NF{print; exit}')"
      state="$(printf "%s" "$line" | awk '{print $2}')"
    fi
    case "$state" in
      device)
        local model; model="$(a shell getprop ro.product.model 2>/dev/null | tr -d '\r')"
        ok "Connected: ${model:-device}"
        return ;;
      unauthorized)
        if [ "$printed_auth" = 0 ]; then
          printf "  %sOn the Portal screen, tap %sAllow%s (check \"Always allow from this computer\").%s\n" "$Y" "$B" "$N$Y" "$N"
          printed_auth=1
        fi ;;
      *)
        if [ "$printed_plug" = 0 ]; then
          printf "  %sPlug the Portal into this computer with a USB-C cable.%s\n" "$Y" "$N"
          printf "  %sOn the Portal: Settings > Debug > ADB Enabled.%s\n" "$D" "$N"
          printed_plug=1
        fi ;;
    esac
    sleep 2
  done
}

# ----- APK install -----------------------------------------------------------
# Portable SHA-256 of a file (macOS shasum / Linux sha256sum); empty if neither tool exists.
sha256() {
  if command -v shasum >/dev/null 2>&1; then shasum -a 256 "$1" | awk '{print $1}'
  elif command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | awk '{print $1}'
  else echo ""; fi
}

# Resolve the latest release's first .apk asset, printed as three lines: download URL, the
# version-stamped asset name (e.g. portal-assistant-v2.1.0.apk), and its sha256 digest (the last
# may be empty for assets uploaded before GitHub recorded digests). An explicit RELEASE_APK_URL
# pins a build; otherwise we ask GitHub for the latest release on RELEASE_REPO. Non-zero if nothing
# resolves (e.g. offline) so the caller can fall back to a cached APK.
resolve_release_asset() {
  if [ -n "${RELEASE_APK_URL:-}" ]; then printf '%s\n%s\n\n' "$RELEASE_APK_URL" "$(basename "${RELEASE_APK_URL%%\?*}")"; return 0; fi
  [ -n "${RELEASE_REPO:-}" ] || return 1
  local json url digest
  json="$(curl -fsSL --retry 3 --retry-all-errors --retry-delay 2 --connect-timeout 30 \
    -H "Accept: application/vnd.github+json" \
    "https://api.github.com/repos/${RELEASE_REPO}/releases/latest" 2>/dev/null)" || return 1
  [ -n "$json" ] || return 1
  url="$(printf '%s' "$json" | grep -o '"browser_download_url"[[:space:]]*:[[:space:]]*"[^"]*\.apk"' | head -1 | sed 's/.*"\(https[^"]*\)".*/\1/')"
  [ -n "$url" ] || return 1
  digest="$(printf '%s' "$json" | grep -o '"digest"[[:space:]]*:[[:space:]]*"sha256:[0-9a-f]*"' | head -1 | sed 's/.*sha256:\([0-9a-f]*\).*/\1/')"
  printf '%s\n%s\n%s\n' "$url" "$(basename "${url%%\?*}")" "$digest"
}

install_app() {
  local apk
  if [ -n "$LOCAL_APK" ]; then
    [ -f "$LOCAL_APK" ] || die "Local build not found: $LOCAL_APK (run ./gradlew assembleDebug first, or pass a path: --local <apk>)."
    apk="$LOCAL_APK"
    step "Using local build: $apk"
  else
    # Cache the release under its real (version-stamped) name and reuse it ONLY when it matches the
    # latest asset name AND its sha256 matches the release digest — so re-running after a new release
    # downloads the update instead of reinstalling a stale cache, and a truncated/corrupt download is
    # caught. A cached APK is used as-is only when GitHub is unreachable. (Use --local to force a build.)
    local cachedir asset url name digest have
    cachedir="$(dirname "$APK_GLOB")"
    asset="$(resolve_release_asset || true)"
    url="$(printf '%s' "$asset" | sed -n 1p)"
    name="$(printf '%s' "$asset" | sed -n 2p)"
    digest="$(printf '%s' "$asset" | sed -n 3p)"
    if [ -n "$url" ] && [ -n "$name" ]; then
      apk="$cachedir/$name"
      have=""; [ -f "$apk" ] && have="$(sha256 "$apk")"
      if [ -f "$apk" ] && { [ -z "$digest" ] || [ -z "$have" ] || [ "$have" = "$digest" ]; }; then
        step "Latest Jarvis release already downloaded ($name) — using it"
      else
        step "Downloading the latest Jarvis release ($name)"
        mkdir -p "$cachedir"
        curl -fSL --retry 3 --retry-all-errors --retry-delay 2 --connect-timeout 30 \
          -o "$apk.part" "$url" || die "Could not download the release APK. Check your connection."
        if [ -n "$digest" ] && [ -n "$(sha256 "$apk.part")" ] && [ "$(sha256 "$apk.part")" != "$digest" ]; then
          rm -f "$apk.part"; die "Downloaded APK failed checksum verification — re-run to retry."
        fi
        mv -f "$apk.part" "$apk"
        find "$cachedir" -maxdepth 1 -name '*.apk' ! -name "$name" -delete 2>/dev/null || true # prune stale copies
        ok "Downloaded $name"
      fi
    else
      # APK_GLOB (config.env, apks/*.apk) must stay unquoted so it expands, and ls -t is the portable way to pick
      # the newest APK in apks/. Only the first line of output is used, and APK file names have no newlines.
      # shellcheck disable=SC2012,SC2086
      apk="$(ls -t $APK_GLOB 2>/dev/null | head -1)"
      [ -n "$apk" ] || die "No cached APK in apks/ and couldn't reach GitHub to download one. Connect to the internet, drop a Jarvis APK in apks/, or use --local."
      warn "Couldn't reach GitHub — installing the cached APK ($(basename "$apk")); it may not be the latest."
    fi
  fi
  step "Installing Jarvis ($(basename "$apk"))"
  # -r keep data on update, -d allow downgrade/same-version reinstall, -g pre-grant runtime perms.
  if a install -r -d -g "$apk" >/dev/null 2>&1; then ok "Installed $PKG"; else die "Install failed."; fi
}

# ----- permissions -----------------------------------------------------------
grant_permissions() {
  step "Granting permissions"
  if a shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1; then ok "Microphone"; else warn "Couldn't grant the microphone — Jarvis can't hear you until you grant it (Settings > Apps > Jarvis > Permissions)."; fi
  if a shell appops set "$PKG" SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1; then ok "Draw-over-apps (the orange recording bar)"; else warn "Couldn't grant draw-over-apps — the orange listening bar won't show."; fi
  # Optional power-user grants — Jarvis runs without them; they just unlock a few tools.
  if a shell cmd notification allow_listener "$NOTIF_LISTENER" >/dev/null 2>&1; then ok "Notification access (media controls)"; else warn "Media-control tool unavailable until you grant notification access on-device."; fi
  if a shell appops set "$PKG" WRITE_SETTINGS allow >/dev/null 2>&1; then ok "Write settings (screen brightness)"; fi
  if a shell cmd notification allow_dnd "$PKG" >/dev/null 2>&1; then ok "Do Not Disturb access"; fi
}

# ----- Gemini API key --------------------------------------------------------
# The key-provisioning logic + the app contract constants live in keyprov.sh, shared with ../setup.sh.
# It calls adb via adb_x() and uses our styled step/ok/warn/die + colour vars (B/D/N/Y) automatically.
adb_x() { a "$@"; }
# shellcheck source=keyprov.sh
. "$SCRIPT_DIR/keyprov.sh"

# ----- hands-free ------------------------------------------------------------
# Removing portal-wake, Meta's "Hey Alexa" detector and the standby/anchor check live in handsfree.sh, shared with
# ../setup.sh.
# shellcheck source=handsfree.sh
. "$SCRIPT_DIR/handsfree.sh"

# ----- launch + standby ------------------------------------------------------
launch_app() {
  # Launch once so onCreate imports the staged key and Android clears the "stopped"
  # state (so BOOT_COMPLETED is delivered after a reboot).
  step "Opening Jarvis once (imports your key, enables auto-start on reboot)"
  if a shell "am start -n $LAUNCH_ACTIVITY" >/dev/null 2>&1; then ok "Launched"; else warn "Couldn't launch — open Jarvis from the app grid once."; fi
}

start_standby() {
  # Bring the resident service up to standby: it stays warm for the next "hey jarvis" / tap and pins the PiP anchor,
  # which lets its wake detector hear. No reboot needed. -f 0x20 = FLAG_INCLUDE_STOPPED_PACKAGES.
  step "Starting Jarvis's background service and hands-free \"hey jarvis\""
  a shell "am broadcast -a $STANDBY_ACTION -n $RECEIVER -f 0x20" >/dev/null 2>&1
  ok "Running in standby"
  report_anchor
}

# ----- top-level actions -----------------------------------------------------
do_install() {
  printf "%sJarvis installer%s\n" "$B" "$N"
  printf "%sInstalls the Jarvis voice assistant on your Portal and starts it.%s\n\n" "$D" "$N"
  resolve_adb
  wait_for_device
  install_app
  remove_portal_wake
  disable_hey_alexa
  grant_permissions
  provision_key 0          # staged BEFORE launch so the first onCreate imports it
  provision_search_key 0   # likewise (optional; Enter skips)
  launch_app
  start_standby
  printf "\n%s✓ Done. Jarvis is installed and ready.%s\n" "$G$B" "$N"
  if key_present_on_device; then
    printf "%sSay \"hey jarvis\" near the Portal, or open Jarvis and tap \"Tap to talk\".%s\n" "$D" "$N"
  else
    printf "%s%sNo API key set — open Jarvis > Settings > API key to add one, or re-run with --key. Until then it can't answer.%s\n" "$Y" "$B" "$N"
  fi
}

# Fresh process so onCreate re-imports whatever was just staged.
relaunch_app() {
  a shell "am force-stop $PKG" >/dev/null 2>&1 || true
  a shell "am start -n $LAUNCH_ACTIVITY" >/dev/null 2>&1 || true
}

require_installed() {
  resolve_adb
  wait_for_device
  a shell "pm path $PKG" >/dev/null 2>&1 || die "Jarvis isn't installed yet — run the installer first."
}

# --key: the Gemini key (force: always (re)ask). Asked interactively, it then offers the Search key too, so the
# double-click Set-Jarvis-Key covers both; given a KEY, it sets only the Gemini key.
do_key() {
  printf "%sJarvis — set the API keys%s\n" "$B" "$N"
  local asked=0; [ -z "$KEY" ] && asked=1
  require_installed
  provision_key 1
  [ "$asked" = "1" ] && provision_search_key 1
  if [ -n "$KEY" ] || [ -n "$SEARCH_KEY" ]; then
    relaunch_app
    printf "\n%s✓ Done. Verify in Jarvis > Settings.%s\n" "$G$B" "$N"
  fi
}

do_search_key() {
  printf "%sJarvis — set the Search key%s\n" "$B" "$N"
  require_installed
  provision_search_key 1
  if [ -n "$SEARCH_KEY" ]; then
    relaunch_app
    printf "\n%s✓ Done. Verify in Jarvis > Settings > Search key.%s\n" "$G$B" "$N"
  fi
}

do_uninstall() {
  printf "%sJarvis uninstaller%s\n\n" "$B" "$N"
  resolve_adb
  wait_for_device
  step "Stopping and removing Jarvis"
  a shell am force-stop "$PKG" >/dev/null 2>&1
  if a uninstall "$PKG" >/dev/null 2>&1; then ok "Uninstalled $PKG"; else warn "Jarvis was not installed."; fi
  restore_hey_alexa
  printf "\n%s✓ Done. Jarvis removed.%s\n" "$G$B" "$N"
}

do_status() {
  resolve_adb; wait_for_device
  step "Current state"
  printf "  Jarvis: %s\n" "$(a shell pm list packages "$PKG" 2>/dev/null | tr -d '\r' | grep -q . && echo installed || echo 'not installed')"
  printf "  Gemini API key: %s\n" "$(key_present_on_device && echo 'set' || echo 'NOT set — Jarvis cannot answer')"
  printf "  Search key: %s\n" "$(search_key_present_on_device && echo 'set' || echo 'not set (optional: Web search on Gemini 4)')"
  printf "  Hands-free: %s\n" "$(anchor_state)"
  printf "  Hey Alexa detector: %s\n" "$(hey_alexa_state)"
}

case "${1:-}" in
  --uninstall|-u) do_uninstall ;;
  --status|-s)    do_status ;;
  --key|-k)       KEY="${2:-}"; do_key ;;
  --search-key)   SEARCH_KEY="${2:-}"; do_search_key ;;
  --local|-l)     LOCAL_APK="${2:-$DEFAULT_BUILD_APK}"; do_install ;;
  --help|-h)      sed -n '2,19p' "$SELF" | sed 's/^# \{0,1\}//' ;;
  "")             do_install ;;
  *)              die "Unknown option: $1 (use --local, --key, --search-key, --uninstall, --status, or no argument)" ;;
esac
