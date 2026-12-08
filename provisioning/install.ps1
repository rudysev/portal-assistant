# Jarvis (portal-assistant) one-click installer for the Meta Portal (Windows).
#
# Finds (or downloads) Android's adb, waits for a connected Portal, then installs Jarvis,
# removes the old portal-wake app and turns off Meta's "Hey Alexa" detector when they're there
# (both hold the one microphone), grants its permissions, walks you through adding your free
# Google Gemini API key (and an optional free Search key), and starts the background service in
# standby, which pins Jarvis's corner window so "hey jarvis" works at once. No Android SDK, no
# build tools, no Node — just this script and a USB-C cable.
#
# Usage:
#   .\install.ps1                  install Jarvis on the connected Portal (downloads the latest release)
#   .\install.ps1 -Local           install a locally built APK (the repo's debug build; -Apk <path> to override)
#   .\install.ps1 -Key             (re)enter the Gemini API key on an already-installed Jarvis (interactive),
#                                  then offer the optional Search key too
#   .\install.ps1 -Key -KeyValue K provide the key non-interactively (mirrors install.sh's `--key <K>`)
#   .\install.ps1 -SearchKey       (re)enter only the optional Search key (Web search on Gemini 4)
#   .\install.ps1 -SearchKey -SearchKeyValue K  provide it non-interactively (mirrors `--search-key <K>`)
#   .\install.ps1 -Uninstall       remove Jarvis from the Portal (and turn Meta's 'Hey Alexa' back on if we turned it off)
#   .\install.ps1 -Status          show whether it's installed, which keys are set, and hands-free state
#
# NOTE: this is the Windows mirror of install.sh. The key logic and the app contract constants
# (staged files api_key.txt / search_key.txt, prefs file assistant.xml, prefs keys gemini_api_key /
# search_key, the verify endpoints, the 30+ / 20+ char format checks) are shared by setup.sh and install.sh via keyprov.sh — the canonical source.
# PowerShell can't source that bash, so the constants/logic below are a hand-kept copy: change keyprov.sh
# and you must mirror it here.
param([switch]$Uninstall, [switch]$Status, [switch]$Local, [switch]$Key, [string]$Apk, [string]$KeyValue,
      [switch]$SearchKey, [string]$SearchKeyValue)

$ErrorActionPreference = "Stop"
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $ScriptDir

# Stock Windows PowerShell 5.1 defaults to old TLS and an IE-based HTML parser, both
# of which break HTTPS downloads from Google / GitHub. Force TLS 1.2 + basic parsing.
try {
  [Net.ServicePointManager]::SecurityProtocol =
      [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12
} catch {}
$PSDefaultParameterValues['Invoke-WebRequest:UseBasicParsing'] = $true

function Step($m){ Write-Host "==> $m" -ForegroundColor Cyan }
function Ok($m){ Write-Host "  [ok] $m" -ForegroundColor Green }
function Warn($m){ Write-Host "  [!] $m" -ForegroundColor Yellow }
function Die($m){ Write-Host "ERROR: $m" -ForegroundColor Red; exit 1 }

# ----- load config.env -------------------------------------------------------
if (-not (Test-Path config.env)) { Die "config.env not found next to this script." }
$cfg = @{}
Get-Content config.env | ForEach-Object {
  $line = $_.Trim()
  if ($line -and -not $line.StartsWith("#") -and $line.Contains("=")) {
    $i = $line.IndexOf("="); $val = $line.Substring($i+1).Trim().Trim('"').Trim("'")
    $cfg[$line.Substring(0,$i).Trim()] = $val
  }
}

# Local-install support (-Local): the repo's standard debug build output. -Apk overrides the path.
$LocalApk = if ($Local) { if ($Apk) { $Apk } else { Join-Path $ScriptDir "..\app\build\outputs\apk\debug\app-debug.apk" } } else { "" }

# ----- resolve adb (bundled -> PATH -> download) -----------------------------
function Resolve-Adb {
  $bundled = Join-Path $ScriptDir "platform-tools\adb.exe"
  if (Test-Path $bundled) { return $bundled }
  $onPath = (Get-Command adb -ErrorAction SilentlyContinue)
  if ($onPath) { return $onPath.Source }
  Step "Android platform-tools (adb) not found - downloading the official package from Google"
  $url = "https://dl.google.com/android/repository/platform-tools-latest-windows.zip"
  $zip = Join-Path $ScriptDir "platform-tools.zip"
  Invoke-WebRequest -Uri $url -OutFile $zip
  Expand-Archive -Path $zip -DestinationPath $ScriptDir -Force
  Remove-Item $zip
  if (-not (Test-Path $bundled)) { Die "adb missing after download." }
  Ok "platform-tools installed locally"
  return $bundled
}
$ADB = Resolve-Adb
function A { & $ADB @args }

# ----- wait for an authorized device -----------------------------------------
function Wait-Device {
  Step "Looking for your Portal"
  A start-server | Out-Null
  $plug=$false; $auth=$false
  while ($true) {
    $raw = @(A devices | Select-Object -Skip 1)   # query adb once per poll, then filter it twice below
    $devs = @($raw | Where-Object { $_ -match "^\S+\s+device\b" } | ForEach-Object { ($_ -split "\s+")[0] })
    if ($devs.Count -gt 1 -and -not $env:ANDROID_SERIAL) { Die "More than one device is connected. Unplug the others and re-run." }
    if ($devs.Count -eq 1) { $env:ANDROID_SERIAL = $devs[0]; $state = "device" }
    else {
      $line = ($raw | Where-Object { $_.Trim() } | Select-Object -First 1)
      $state = if ($line) { ($line -split "\s+")[1] } else { "" }
    }
    switch ($state) {
      "device" { $model = "$(A shell getprop ro.product.model)".Trim(); Ok "Connected: $model"; return }
      "unauthorized" { if (-not $auth) { Warn "On the Portal screen, tap Allow (check 'Always allow from this computer')."; $auth=$true } }
      default { if (-not $plug) { Warn "Plug the Portal into this PC via USB-C. On the Portal: Settings > Debug > ADB Enabled."; $plug=$true } }
    }
    Start-Sleep -Seconds 2
  }
}

# ----- APK install -----------------------------------------------------------
# SHA-256 (lowercase hex) of a file.
function Get-Sha256 { param($Path) (Get-FileHash -Algorithm SHA256 -Path $Path).Hash.ToLower() }

# Resolve the latest release's first .apk asset as an object: Url, version-stamped Name, and sha256
# Digest (Digest may be "" for assets uploaded before GitHub recorded one). An explicit
# RELEASE_APK_URL pins a build; otherwise ask GitHub for the latest release on RELEASE_REPO. Returns
# $null when nothing resolves (e.g. offline) so the caller can fall back to a cached APK.
function Resolve-ReleaseAsset {
  if ($cfg["RELEASE_APK_URL"]) {
    $u = $cfg["RELEASE_APK_URL"]
    return [pscustomobject]@{ Url = $u; Name = (Split-Path -Leaf (($u -split '\?')[0])); Digest = "" }
  }
  if (-not $cfg["RELEASE_REPO"]) { return $null }
  try {
    $rel = Invoke-RestMethod -Uri "https://api.github.com/repos/$($cfg["RELEASE_REPO"])/releases/latest" `
      -Headers @{ "User-Agent" = "portal-assistant-installer"; "Accept" = "application/vnd.github+json" }
    $asset = $rel.assets | Where-Object { $_.name -like "*.apk" } | Select-Object -First 1
    if (-not $asset) { return $null }
    $digest = ""
    if ($asset.digest -and $asset.digest -like "sha256:*") { $digest = $asset.digest.Substring(7) }
    return [pscustomobject]@{ Url = $asset.browser_download_url; Name = $asset.name; Digest = $digest }
  } catch { return $null }
}

function Install-App {
  if ($LocalApk) {
    if (-not (Test-Path $LocalApk)) { Die "Local build not found: $LocalApk (run .\gradlew assembleDebug first, or pass -Apk <path>)." }
    $apk = Get-Item $LocalApk
    Step "Using local build: $($apk.FullName)"
  } else {
    # Cache the release under its real (version-stamped) name and reuse it ONLY when it matches the
    # latest asset name AND its sha256 matches the release digest - so re-running after a new release
    # downloads the update instead of reinstalling a stale cache, and a corrupt download is caught.
    # A cached APK is used as-is only when GitHub is unreachable. (Use -Local to force a build.)
    $dir = Split-Path -Parent $cfg["APK_GLOB"]
    $asset = Resolve-ReleaseAsset
    if ($asset -and $asset.Url -and $asset.Name) {
      $dest = Join-Path $dir $asset.Name
      $fresh = (Test-Path $dest) -and ((-not $asset.Digest) -or ((Get-Sha256 $dest) -eq $asset.Digest))
      if ($fresh) {
        Step "Latest Jarvis release already downloaded ($($asset.Name)) - using it"
      } else {
        Step "Downloading the latest Jarvis release ($($asset.Name))"
        New-Item -ItemType Directory -Force -Path $dir | Out-Null
        $part = "$dest.part"
        $oldPref = $ProgressPreference; $ProgressPreference = "SilentlyContinue"  # the progress bar cripples large downloads on Windows PowerShell 5.1
        try { Invoke-WebRequest -Uri $asset.Url -OutFile $part } finally { $ProgressPreference = $oldPref }
        if ($asset.Digest -and (Get-Sha256 $part) -ne $asset.Digest) {
          Remove-Item -Force $part; Die "Downloaded APK failed checksum verification - re-run to retry."
        }
        Move-Item -Force $part $dest
        Get-ChildItem -Path (Join-Path $dir "*.apk") -ErrorAction SilentlyContinue | Where-Object { $_.Name -ne $asset.Name } | Remove-Item -Force -ErrorAction SilentlyContinue  # prune stale copies
        Ok "Downloaded $($asset.Name)"
      }
      $apk = Get-Item $dest
    } else {
      $apk = Get-ChildItem -Path $cfg["APK_GLOB"] -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending | Select-Object -First 1
      if (-not $apk) { Die "No cached APK in apks\ and couldn't reach GitHub to download one. Connect to the internet, drop a Jarvis APK in apks\, or use -Local." }
      Warn "Couldn't reach GitHub - installing the cached APK ($($apk.Name)); it may not be the latest."
    }
  }
  Step "Installing Jarvis ($($apk.Name))"
  A install -r -d -g $apk.FullName | Out-Null
  Ok "Installed $($cfg["PKG"])"
}

# ----- permissions -----------------------------------------------------------
function Grant-Permissions {
  Step "Granting permissions"
  A shell pm grant $cfg["PKG"] android.permission.RECORD_AUDIO | Out-Null; Ok "Microphone"
  A shell appops set $cfg["PKG"] SYSTEM_ALERT_WINDOW allow | Out-Null; Ok "Draw-over-apps (the orange recording bar)"
  A shell cmd notification allow_listener $cfg["NOTIF_LISTENER"] | Out-Null; Ok "Notification access (media controls)"
  A shell appops set $cfg["PKG"] WRITE_SETTINGS allow | Out-Null; Ok "Write settings (screen brightness)"
  A shell cmd notification allow_dnd $cfg["PKG"] | Out-Null; Ok "Do Not Disturb access"
}

# ----- Gemini API key --------------------------------------------------------
# Jarvis is "bring your own key": each user supplies their own free Google Gemini key.
# Without a key the app installs and opens, but every conversation fails to connect.
function Key-Present {
  $staged = "$(A shell "[ -f $($cfg["EXTDIR"])/api_key.txt ] && echo yes")".Trim()
  if ($staged -eq "yes") { return $true }
  # 2>/dev/null suppresses the device shell's stderr — NOT 2>`$null, which PowerShell would send to the
  # device as the literal string "2>$null" (an empty/ambiguous redirect on Android sh, so the read fails).
  $prefs = (A shell "run-as $($cfg["PKG"]) cat shared_prefs/assistant.xml 2>/dev/null")
  return ($prefs -match 'name="gemini_api_key"')
}

function Valid-KeyFormat($k){ return ($k -match '^[A-Za-z0-9._-]{30,}$') }

# Live check against the same endpoint the app uses. Returns 'ok' / 'rejected' / 'unknown'.
function Verify-KeyLive($k) {
  try {
    Invoke-WebRequest -Uri "https://generativelanguage.googleapis.com/v1beta/models?key=$k" -TimeoutSec 15 | Out-Null
    Write-Host "      [ok] Key verified with Google" -ForegroundColor Green
    return "ok"
  } catch {
    $code = $null
    try { $code = [int]$_.Exception.Response.StatusCode } catch {}
    if ($code -in 400,401,403) { Write-Host "      [x] Google rejected this key (HTTP $code)" -ForegroundColor Red; return "rejected" }
    Write-Host "      [!] Couldn't reach Google to verify - staging anyway" -ForegroundColor Yellow
    return "unknown"
  }
}

# Step-by-step instructions + a paste prompt; loops until a usable key (or empty to skip). Returns the key ("" = skipped).
function Prompt-ForKey {
  Write-Host ""
  Write-Host "  ------------------------------------------------------------------" -ForegroundColor White
  Write-Host "  Jarvis needs a free Google Gemini API key to work. To create one:" -ForegroundColor White
  Write-Host ""
  Write-Host "    1. On a computer or phone, open:  https://aistudio.google.com/apikey"
  Write-Host "    2. Sign in with your Google account."
  Write-Host "    3. Click  'Create API key'."
  Write-Host "    4. Pick a Google Cloud project (or let it create one), then Create."
  Write-Host "    5. Click the copy icon to copy the key."
  Write-Host ""
  Write-Host "  The key is stored only on your Portal. You can change it later in" -ForegroundColor DarkGray
  Write-Host "  Jarvis > Settings > API key." -ForegroundColor DarkGray
  Write-Host "  ------------------------------------------------------------------" -ForegroundColor White
  while ($true) {
    $reply = (Read-Host "`n  Paste your key and press Enter (or just Enter to skip)").Trim()
    if (-not $reply) {
      Warn "No key entered. Jarvis will install but won't be able to answer until you add a key in Settings > API key (or re-run with -Key)."
      return ""
    }
    if (-not (Valid-KeyFormat $reply)) { Write-Host "      That doesn't look like a key (expected 30+ chars, letters/digits). Try again."; continue }
    if ((Verify-KeyLive $reply) -eq "rejected") { Write-Host "      Let's try again."; continue }
    return $reply
  }
}

# Write a key to the app's files dir as $name, for import-once on next launch. Pushed from a host temp file,
# never inside an adb command string (keeps it out of the process list and the device shell's quoting).
# Returns $true when staged.
function Stage-File($k, $name) {
  $ext = $cfg["EXTDIR"]; $tmp = "$ext/$($cfg["PKG"]).tmp_$name"
  $host_ = [IO.Path]::GetTempFileName()
  try {
    [IO.File]::WriteAllText($host_, $k)   # UTF-8, no BOM, no trailing newline
    A shell "mkdir -p $ext" | Out-Null
    A push $host_ $tmp | Out-Null
    if ($LASTEXITCODE -ne 0) { return $false }
    A shell "mv $tmp $ext/$name" | Out-Null
    return ($LASTEXITCODE -eq 0)
  } finally { Remove-Item -Force $host_ -ErrorAction SilentlyContinue }
}

function Stage-Key($k) {
  if (Stage-File $k "api_key.txt") { Ok "Key saved to the Portal ($($k.Length) chars) - Jarvis imports it on launch." }
  else { Warn "Couldn't save the key to the Portal - add it in Jarvis > Settings > API key." }
}

# force=$true always (re)asks even when a key is present; otherwise an existing device key is preserved.
# Returns $true when a key is in place afterwards (staged now or already present), $false when skipped.
function Provision-Key([bool]$force) {
  Step "Google Gemini API key"
  $k = $KeyValue
  if ($k) {
    $k = $k.Trim()
    if (-not (Valid-KeyFormat $k)) { Die "Provided key doesn't look valid (expected 30+ chars)." }
    if ((Verify-KeyLive $k) -eq "rejected") { Die "Google rejected the key - aborting." }
  } elseif ((Key-Present) -and (-not $force)) {
    Ok "A key is already set on this Portal - keeping it. (Re-run with -Key to change it.)"
    return $true
  } else {
    $k = Prompt-ForKey
  }
  if ($k) { Stage-Key $k; return $true }
  return $false
}

# ----- Search key (optional) -------------------------------------------------
# The user's own free Tavily key, only used on Gemini 4 (Web search). Same import-once contract.
function Search-Key-Present {
  $staged = "$(A shell "[ -f $($cfg["EXTDIR"])/search_key.txt ] && echo yes")".Trim()
  if ($staged -eq "yes") { return $true }
  $prefs = (A shell "run-as $($cfg["PKG"]) cat shared_prefs/assistant.xml 2>/dev/null")
  return ($prefs -match 'name="search_key"')
}

function Valid-SearchKeyFormat($k){ return ($k -match '^[A-Za-z0-9._-]{20,}$') }

# Mirrors SearchKeyCheck: the usage endpoint (no search credit spent). Returns 'ok' / 'rejected' / 'unknown'.
function Verify-SearchKeyLive($k) {
  try {
    Invoke-WebRequest -Uri "https://api.tavily.com/usage" -Headers @{ Authorization = "Bearer $k" } -TimeoutSec 15 | Out-Null
    Write-Host "      [ok] Search key verified" -ForegroundColor Green
    return "ok"
  } catch {
    $code = $null
    try { $code = [int]$_.Exception.Response.StatusCode } catch {}
    if ($code -in 401,403) { Write-Host "      [x] The search service rejected this key (HTTP $code)" -ForegroundColor Red; return "rejected" }
    Write-Host "      [!] Couldn't verify the search key - staging anyway" -ForegroundColor Yellow
    return "unknown"
  }
}

# Optional: instructions + a paste prompt; Enter skips. Returns the key ("" = skipped).
function Prompt-ForSearchKey {
  Write-Host ""
  Write-Host "  Optional, so you can skip it: a free Search key is only used on Gemini 4, where it lets"
  Write-Host "  Jarvis look up news, scores, prices and opening hours. Without one it can still check the weather."
  Write-Host ""
  Write-Host "    1. Open:  https://app.tavily.com  and sign up (free, no card)."
  Write-Host "    2. Copy the API key shown on the overview page (starts with tvly-)."
  Write-Host ""
  Write-Host "  You can add or change it later in Jarvis > Settings > Search key." -ForegroundColor DarkGray
  while ($true) {
    $reply = (Read-Host "`n  Paste your Search key and press Enter (or just Enter to skip)").Trim()
    if (-not $reply) { Ok "Skipped the Search key."; return "" }
    if (-not (Valid-SearchKeyFormat $reply)) { Write-Host "      That doesn't look like a key (expected 20+ chars, letters/digits). Try again."; continue }
    if ((Verify-SearchKeyLive $reply) -eq "rejected") { Write-Host "      Let's try again."; continue }
    return $reply
  }
}

# Like Provision-Key: force=$true always asks; otherwise a key already on the device is kept.
# Returns $true when a key was staged now.
function Provision-SearchKey([bool]$force) {
  Step "Search key (optional, only used on Gemini 4)"
  $k = $SearchKeyValue
  if ($k) {
    $k = $k.Trim()
    if (-not (Valid-SearchKeyFormat $k)) { Die "Provided Search key doesn't look valid (expected 20+ chars)." }
    if ((Verify-SearchKeyLive $k) -eq "rejected") { Die "The search service rejected the key - aborting." }
  } elseif ((Search-Key-Present) -and (-not $force)) {
    Ok "A Search key is already set on this Portal - keeping it."
    return $false
  } else {
    $k = Prompt-ForSearchKey
  }
  if ($k) {
    if (Stage-File $k "search_key.txt") { Ok "Search key saved to the Portal ($($k.Length) chars) - Jarvis imports it on launch."; return $true }
    Warn "Couldn't save the Search key to the Portal - add it in Jarvis > Settings > Search key."
  }
  return $false
}

# ----- hands-free ------------------------------------------------------------
# Mirror of handsfree.sh (shared by install.sh and setup.sh): change one, change the other.

# True when $p is installed, enabled or not (`pm path` also finds a disabled package).
function Pkg-Installed($p) { return [bool]((A shell "pm path $p") -match "^package:") }

# Jarvis listens for "hey jarvis" itself now. portal-wake would hold the same mic, so it goes. Silent when absent.
$script:PortalWakeRemoved = $false
function Remove-PortalWake {
  $w = $cfg["PORTAL_WAKE_PKG"]
  if (-not (Pkg-Installed $w)) { return }
  Step "Removing portal-wake (Jarvis now listens for 'hey jarvis' itself)"
  A shell "am force-stop $w" | Out-Null
  if ((A uninstall $w) -match "Success") { $script:PortalWakeRemoved = $true; Ok "Removed portal-wake ($w)" }
  else { Warn "Couldn't remove portal-wake - uninstall it from the Portal's app settings, or it will fight Jarvis for the mic." }
}

# Meta's native "Hey Alexa" detector (gen1) holds the one handset mic, so it's disabled when it's installed. The
# HEY_ALEXA_MARKER file on the device records that this installer disabled it, so -Uninstall re-enables only what it
# turned off. Found already disabled: if portal-wake was just removed, its installer did that and we take it over.
function HeyAlexa-Marked { return ("$(A shell "[ -f $($cfg["HEY_ALEXA_MARKER"]) ] && echo yes")".Trim() -eq "yes") }
function HeyAlexa-Disabled { $m = $cfg["MILLENNIUM_PKG"]; return [bool]((A shell "pm list packages -d $m") -match "^package:$m$") }
function Mark-HeyAlexa { A shell "touch $($cfg["HEY_ALEXA_MARKER"])" | Out-Null }

function Disable-HeyAlexa {
  $m = $cfg["MILLENNIUM_PKG"]
  if (-not (Pkg-Installed $m)) { return }
  Step "Freeing the microphone (turning off Meta's 'Hey Alexa' detector)"
  if (HeyAlexa-Disabled) {
    if ($script:PortalWakeRemoved) { Mark-HeyAlexa }
    Ok "'Hey Alexa' detector already off"
    return
  }
  A shell "pm disable-user --user 0 $m" | Out-Null
  if (HeyAlexa-Disabled) {
    Mark-HeyAlexa
    Ok "Turned off the 'Hey Alexa' detector ($m); uninstalling Jarvis turns it back on"
  } else { Warn "Couldn't turn off $m - 'hey jarvis' may miss while Meta's 'Hey Alexa' detector holds the mic." }
}

# Uninstall: re-enable the detector only if this installer (or portal-wake's, taken over) disabled it.
function Restore-HeyAlexa {
  if (-not (HeyAlexa-Marked)) { return }
  $m = $cfg["MILLENNIUM_PKG"]
  Step "Turning Meta's 'Hey Alexa' detector back on"
  A shell "pm enable $m" | Out-Null
  if (-not (HeyAlexa-Disabled)) {
    A shell "rm -f $($cfg["HEY_ALEXA_MARKER"])" | Out-Null
    Ok "Re-enabled $m"
  } else { Warn "Couldn't re-enable $m - turn it back on from the Portal's app settings." }
}

# --Status line (mirror of handsfree.sh's hey_alexa_state).
function HeyAlexa-State {
  if (-not (Pkg-Installed $cfg["MILLENNIUM_PKG"])) { return "not on this Portal" }
  if (-not (HeyAlexa-Disabled)) { return "on" }
  if (HeyAlexa-Marked) { return "off (turned off by Jarvis; uninstalling Jarvis turns it back on)" }
  return "off"
}

# True when the PiP anchor (Jarvis's corner window) is in the pinned stack: one of its records (indented four or more
# spaces) inside a "  Stack #N: ... mode=pinned" section of `dumpsys activity activities` (mirror of handsfree.sh's
# anchor_pinned). A record anywhere else (a fullscreen stack, e.g. finishing after a failed PiP entry) isn't a pinned
# anchor, nor is the two-space "ResumedActivity:" trailer. A section ends at the next stack or at a line indented less
# than two spaces.
function Anchor-Pinned {
  $anchor = "$($cfg["PKG"])/.PipAnchorActivity"
  $pinned = $false
  foreach ($line in @(A shell "dumpsys activity activities")) {
    if ($line -match '^ *Stack #\d+:') { $pinned = $line -match 'mode=pinned'; continue }
    if ($line -match '^ ?\S') { $pinned = $false }
    if ($pinned -and $line -match '^    ' -and $line.Contains($anchor)) { return $true }
  }
  return $false
}

# Waits up to ANCHOR_WAIT_SECONDS for the anchor to be pinned (mirror of handsfree.sh's await_anchor).
function Await-Anchor {
  $wait = if ($env:ANCHOR_WAIT_SECONDS) { [int]$env:ANCHOR_WAIT_SECONDS } else { 15 }
  for ($i = 0; $i -lt $wait; $i++) {
    if (Anchor-Pinned) { return $true }
    Start-Sleep -Seconds 1
  }
  return $false
}

# ----- launch + standby ------------------------------------------------------
function Launch-App {
  Step "Opening Jarvis once (imports your key, enables auto-start on reboot)"
  A shell "am start -n $($cfg["LAUNCH_ACTIVITY"])" | Out-Null
  Ok "Launched"
}
# Bring the resident service up to standby: it stays warm for the next "hey jarvis" / tap and pins the PiP anchor
# (Jarvis's corner window), which lets its wake detector hear. No reboot needed. Then wait up to
# ANCHOR_WAIT_SECONDS for the anchor to be pinned (mirror of handsfree.sh's report_anchor).
function Start-Standby {
  Step "Starting Jarvis's background service and hands-free 'hey jarvis'"
  A shell "am broadcast -a $($cfg["STANDBY_ACTION"]) -n $($cfg["RECEIVER"]) -f 0x20" | Out-Null
  Ok "Running in standby"
  if (Await-Anchor) {
    Ok "Hands-free on: Jarvis's corner window (the anchor) is pinned, so 'hey jarvis' works from any screen"
    return
  }
  Warn "Jarvis's corner window hasn't shown yet; 'hey jarvis' works once it's pinned. If it doesn't appear, open"
  Warn "Jarvis once, and check that hands-free is on in Jarvis > Settings."
}

# ----- top-level actions -----------------------------------------------------
if ($Status) {
  Wait-Device
  Step "Current state"
  $inst = (A shell pm list packages $cfg["PKG"]) -match "package:"
  Write-Host "  Jarvis: $(if ($inst) {'installed'} else {'not installed'})"
  Write-Host "  Gemini API key: $(if (Key-Present) {'set'} else {'NOT set - Jarvis cannot answer'})"
  Write-Host "  Search key: $(if (Search-Key-Present) {'set'} else {'not set (optional: Web search on Gemini 4)'})"
  Write-Host "  Hands-free: $(if (Anchor-Pinned) {"on (Jarvis's corner window is pinned)"} else {"off (Jarvis's corner window isn't showing; open Jarvis once, or check Jarvis > Settings)"})"
  Write-Host "  Hey Alexa detector: $(HeyAlexa-State)"
  exit 0
}

if ($Uninstall) {
  Write-Host "Jarvis uninstaller`n"
  Wait-Device
  Step "Stopping and removing Jarvis"
  A shell am force-stop $cfg["PKG"] | Out-Null
  A uninstall $cfg["PKG"] | Out-Null
  Restore-HeyAlexa
  Write-Host "`n[ok] Done. Jarvis removed." -ForegroundColor Green
  exit 0
}

function Relaunch-App {
  A shell am force-stop $cfg["PKG"] | Out-Null   # fresh process re-imports the staged key
  A shell "am start -n $($cfg["LAUNCH_ACTIVITY"])" | Out-Null
}

function Require-Installed {
  Wait-Device
  if (-not ((A shell pm path $cfg["PKG"]) -match "package:")) { Die "Jarvis isn't installed yet - run the installer first." }
}

# -Key: the Gemini key (always (re)ask). Asked interactively, it then offers the Search key too, so the
# double-click Set-Jarvis-Key covers both; with -KeyValue it sets only the Gemini key.
if ($Key) {
  Write-Host "Jarvis - set the API keys`n"
  Require-Installed
  # Only relaunch (to import) and report success if a key was actually set — skipping leaves Jarvis as-is.
  $set = Provision-Key $true
  if (-not $KeyValue) { $set = (Provision-SearchKey $true) -or $set }
  if ($set) {
    Relaunch-App
    Write-Host "`n[ok] Done. Verify in Jarvis > Settings." -ForegroundColor Green
  }
  exit 0
}

if ($SearchKey) {
  Write-Host "Jarvis - set the Search key`n"
  Require-Installed
  if (Provision-SearchKey $true) {
    Relaunch-App
    Write-Host "`n[ok] Done. Verify in Jarvis > Settings > Search key." -ForegroundColor Green
  }
  exit 0
}

Write-Host "Jarvis installer" -ForegroundColor White
Write-Host "Installs the Jarvis voice assistant on your Portal and starts it.`n" -ForegroundColor DarkGray
Wait-Device
Install-App
Remove-PortalWake
Disable-HeyAlexa
Grant-Permissions
[void](Provision-Key $false)   # discard the bool — the final Key-Present check below drives the message
[void](Provision-SearchKey $false)
Launch-App
Start-Standby
Write-Host "`n[ok] Done. Jarvis is installed and ready." -ForegroundColor Green
if (Key-Present) {
  Write-Host "Say 'hey jarvis' near the Portal, or open Jarvis and tap 'Tap to talk'." -ForegroundColor DarkGray
} else {
  Write-Host "No API key set - open Jarvis > Settings > API key to add one, or re-run with -Key. Until then it can't answer." -ForegroundColor Yellow
}
