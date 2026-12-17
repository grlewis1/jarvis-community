# Android phone and Wear OS watch

The phone and watch apps are **optional add-ons**. Select **Mobile add-on (Android)** and
optionally **Watch add-on (Wear OS)** in the installer, then install them on your
devices from the hub's **Add-ons** page. The installer cannot push APKs to a phone or
watch. You can add the packages later by placing the APKs in `<install>\addons`
(Windows) or the install folder's `addons` (server).

Requirements:

- Android 12 or newer phone (minSdk 31).
- Wear OS 3 or newer watch (minSdk 30) if using the watch add-on; the phone app is
  required.
- The phone and hub able to reach each other (same LAN, VPN, or an HTTPS reverse proxy).
- For the watch: ADB sideloading or a Play internal-testing track. Consumer Wear OS
  watches generally cannot install an arbitrary APK from a web page.

> **Test-build status:** both APKs are compiled, signed with the community key, and
> statically checked; they have **not** been installed on a physical phone/watch or an
> emulator by the build process. The pairing client matches the hub API, but a live
> on-device pairing has not been executed here. See [Audit](AUDIT.md).

## Install the phone app

1. Make sure the phone add-on was selected in the installer and enabled in setup.
2. On your computer, open the hub's **HUD → Add-ons** and show the **download QR** (it
   points to `<hub>/addons`). Scan it with the phone, or open `<hub>/addons` in the
   phone's browser.
3. Download and install `Jarvis-Android-0.8.3-community.apk`. Android will ask you to
   allow installs from the browser; allow it for this install. Play Protect may scan the
   APK because it is sideloaded.
4. **If an older JARVIS test build is installed, uninstall it first.** This community
   build has a different signing certificate; Android will otherwise reject the update
   with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`. Uninstalling also clears the old app's
   stored token.
5. Open JARVIS. On first run (no hub configured) it opens the setup sheet.

### Pairing (recommended)

1. In the hub **HUD → Add-ons**, choose **Pair phone**. This creates a one-time code
   valid for five minutes and shows a QR/link:
   `jarvis://pair?url=<hub>&code=<one-time-code>`.
2. Scan the QR with the phone. Android opens JARVIS, which exchanges the code through
   `POST {hub}/api/pair`, saves the returned token in private app preferences and
   reconnects. You should see **PAIRED**.
3. The QR is single-use. Generate a new one if it expires. Codes are returned over the
   connection you scan them from; do not share them.
4. If the link does not open, use the manual fields below.

### Manual setup

Open the phone's **SETTINGS** (visible in the header, or long-press the JARVIS title):

- **HUB URL** — e.g. `http://192.168.1.20:8099` (the address shown in the hub's
  Add-ons/pairing panel, not `127.0.0.1`).
- **BACKUP HUB URL (OPTIONAL)** — optional second address, e.g. a VPN/TLS URL.
- **HUB TOKEN** — the hub access token from **HUD → Settings → Security**. Treat it like
  a password.
- Save. The app restarts its clients/notification stream so the new settings apply.

The token and URLs are kept in the app's private preferences; `allowBackup` is false.
They are not compiled into the APK and are not in the repository.

## What the phone does

- Chat with the hub (and voice when the hub has STT/TTS configured).
- Foreground notification stream for approvals, agent-task results and other alerts;
  notification actions (approve/decline) go through the hub.
- Home Assistant approvals and agent job status via the hub.
- Watch relay: the watch sends questions and approval answers through the phone.

The phone no longer has a compiled DeepSeek key or a direct-LLM offline fallback. If the
hub is unreachable, chat uses its normal reconnect/error handling rather than silently
calling a different service. Other hub-dependent panels (for example older container or
media panels) may show no data because this edition does not provide those services;
that is expected.

## Watch

1. Pair the watch with the phone through Wear OS as usual, enable developer options and
   ADB debugging (or use an internal-testing track if you publish one).
2. Install the watch APK. Both APKs have application id `dev.jarvis.terminal` and are
   signed with the same community certificate, which Wear OS Data Layer requires. If
   your phone build was produced with a different key, rebuild both.
3. Examples (with ADB over Wi-Fi or USB):

   ```text
   adb install -r Jarvis-Android-0.8.3-community.apk
   adb -s <watch-serial> install -r Jarvis-Wear-0.2.4-community.apk
   ```

   The exact filenames are in the release. You can also use the Wear OS emulator if you
   have one.
4. The watch has no hub URL/token of its own. It talks to the phone over the Wear OS
   Data Layer; the phone relays to the hub. Keep the phone app installed and connected.

Watch functions depend on the phone app and hub: quick questions, voice via the hub's
TTS, notification cards, and approval cards. If the hub has no voice provider, voice
parts are unavailable.

## Updates

- **Phone:** the hub exposes `/update/android.json` and `/update/JARVIS-latest.apk`.
  The app checks the configured hub for a higher versionCode and asks Android to install
  the update (size/SHA-256 verified by the app; Android installer still prompts). A new
  version must be signed with the same community key to install over the old one.
  Installing a new hub/installer release updates the add-on payload; opening the phone
  app then offers the update.
- **Watch:** no self-updater in this build. Reinstall the newer watch APK with ADB or
  your internal-testing track.

The signing keystore used for version 0.8.3/0.2.4 is the community debug key; it is
**not** distributed in the installer or repository. Keep a secure backup: future APK
updates must use the same key. (The private build keystore is stored under the project's
ignored `.audit/` folder as `mobile-debug.keystore` with a properties sidecar.)

## Security notes

- The app allows cleartext HTTP so a user-entered LAN hub address works. Prefer HTTPS
  (a reverse proxy or VPN URL) when the hub is reachable outside your trusted LAN. Do
  not use plain HTTP over the public internet.
- A paired phone holds the hub access token, which grants full control of that hub.
  Use a separate hub for testing if you are unsure. Rotating the hub token signs out
  paired clients.
- Pairing QR codes are single-use and expire; still avoid showing them on a screen
  someone else can capture.
- The watch uses the phone's relay; treating the phone as trusted also trusts the watch
  connected to it.
- The APK is signed with a debug certificate and not published on Google Play; sideload
  only from your own hub/release. Do not install a copy from someone else.
- Uninstall the phone app to remove its stored token; rotate the hub token if a device
  is lost.

## Troubleshooting

- **"App not installed" / signature error** — uninstall the old JARVIS build, then
  install the community APK. Phone and watch must share the same signer.
- **Cannot reach hub** — confirm the hub is listening on LAN (Setup/Settings network),
  that the firewall allows TCP 8099, and that the phone uses the LAN/VPN address shown by
  the hub, not `127.0.0.1`. Check the hub's URL has no trailing path.
- **Pairing fails/expired** — generate a fresh code in Add-ons; ensure phone and hub
  clocks are reasonable and the hub URL in the QR is reachable from the phone.
- **Watch messages fail** — confirm both apps are installed with the same app id and
  certificate, the watch is paired to the phone, and the phone app's relay/notification
  service is running.
- **No notifications** — allow notification permission for JARVIS; the foreground
  service must remain allowed by Android battery settings.
