# Install Jarvis on your Portal

No building, no command line, no developer tools. You just need the Portal, a USB‑C
cable, a computer, and a **free Google Gemini API key** (the installer walks you through
getting one).

## Before you start: get a free Gemini API key

Jarvis uses Google's Gemini to listen and talk, so it needs **your own** free API key.
The installer will prompt you for it, but you can grab it first:

1. On a computer or phone, open **https://aistudio.google.com/apikey**
2. Sign in with your Google account.
3. Click **Create API key**, pick a project (or let it create one), then **Create**.
4. Click the copy icon to copy the key. Keep it handy to paste during install.

> The key is stored **only on your Portal**. You can add or change it anytime in
> **Jarvis → Settings → API key**.

## Steps

1. **On the Portal:** open **Settings → Debug** and turn on **ADB Enabled**.
2. **Connect** the Portal to your computer with a **USB‑C cable**.
3. **Double-click** the installer for your computer:
   - **macOS:** `Install-Jarvis.command`
   - **Windows:** `Install-Jarvis.bat`
4. When the Portal screen shows **"Allow USB debugging?"**, tap **Allow** (tick
   "Always allow from this computer").
5. **When prompted, paste your Gemini API key** and press Enter. The installer checks it
   with Google before saving.
6. Wait for **"Done."** — say **"hey jarvis"** from any screen, or open **Jarvis** from the
   Portal's app grid. A small Jarvis window sits in the bottom‑right corner: that's what lets
   Jarvis hear "hey jarvis" while another app or the launcher is in front. No reboot needed.

The installer does everything else automatically: it downloads Android's `adb` if you
don't have it, downloads the app, installs it, grants the microphone and the other
permissions, saves your key, and starts Jarvis in the background with hands‑free "hey jarvis"
on. Jarvis is the only app you need: if the older **portal-wake** app is on the Portal, the
installer removes it (two apps would fight over the one microphone). On a Portal with Meta's
built‑in **"Hey Alexa"** detector, it turns that detector off for the same reason.

## About the API key (important)

- **No key = Jarvis can't answer.** You can finish the install *without* a key (just
  press Enter at the prompt to skip), but every conversation will fail to connect until
  you add one. The installer tells you this clearly and leaves Jarvis installed.
- **Add or change it later** anytime: re-run with **`Set-Jarvis-Key`**
  (`.command` on macOS, `.bat` on Windows), or on the Portal in
  **Jarvis → Settings → API key**.
- **Optional Search key.** After the Gemini key, the installer offers a free Search key
  (from [tavily.com](https://app.tavily.com), no card). You can skip it by pressing Enter:
  it's only used on Gemini 4, where it lets Jarvis look up news, scores, prices and
  opening hours (weather works without it). `Set-Jarvis-Key` offers it too, or add it in **Jarvis → Settings → Search key**.
- **Updating Jarvis?** If a key is already on the Portal, the installer **keeps it** and
  won't ask again — your conversations and key survive the update. Use `Set-Jarvis-Key`
  if you actually want to change it.

## To remove it

Double-click **`Uninstall-Jarvis`** (`.command` on macOS, `.bat` on Windows). If the installer
turned Meta's "Hey Alexa" detector off, the uninstaller turns it back on; if it was already off
for some other reason, it stays off.

## Notes & troubleshooting

- **Windows "blocked files":** Windows marks files downloaded from the internet as
  blocked. If a script won't run, right-click it → **Properties** → tick **Unblock** →
  **OK**, then try again.
- **macOS "unidentified developer":** if double-clicking is blocked, right-click
  `Install-Jarvis.command` → **Open** → **Open**.
- **"More than one device is connected":** unplug other Android devices and re-run.
- **"hey jarvis" does nothing:** check that Jarvis's small corner window is showing. The Portal
  only lets an app with a window on screen use the microphone, so without it Jarvis can't hear the
  wake word. If you closed it, Jarvis puts it back after a short while; opening Jarvis once also
  brings it back, and so does checking that hands‑free is on in **Jarvis → Settings**. You can
  always open Jarvis and tap **Tap to talk**. `install.sh --status` (`-Status`) shows whether the
  corner window is pinned.
- **Advanced:** the scripts (`install.sh` / `install.ps1`) also accept `--local`
  (`-Local`) to install a locally built APK, `--key` (`-Key`) to re-enter the API key, `--search-key` (`-SearchKey`) to set only the Search key,
  plus `--uninstall` (`-Uninstall`) and `--status` (`-Status`). `--local` uses the repo's
  debug build (`app/build/.../app-debug.apk`), or pass a path (`--local <apk>` /
  `-Apk <path>`); you can also drop an `.apk` into an `apks/` folder next to the scripts.
  Otherwise the latest published release is downloaded. Settings live in `config.env`.
