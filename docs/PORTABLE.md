# Portable Windows ZIP (no installer)

`Jarvis-Portable-<version>.zip` is a complete Windows package for people who would rather
not run an installer, or as a fallback if SmartScreen blocks the installer. Extract it
anywhere (including a path with spaces) and run a launcher. Nothing is written to
Program Files, the registry, Start menu or Startup.

It contains the same hub, bundled Node runtime, web HUD, desktop HUD, runners, add-ons
(Android + Wear), docs and license files as the installer. Add-ons are present and can be
enabled in setup; there is no component page.

## Start it

1. Extract the whole ZIP to a folder you can write to, e.g. `D:\Tools\JARVIS`.
2. Run one of:
   - **`Start-Jarvis.cmd`** — starts the hub hidden (if it is not already running) and
     opens the HUD/setup page in your browser.
   - **`Start-Desktop.cmd`** — opens the desktop HUD; before setup it opens the browser
     setup page instead.
   - **`Start-Jarvis-Console.cmd`** — debugging only; shows the hub console.
3. Complete the setup wizard as usual. Settings, memory, conversations and API keys are
   stored in `data\` inside the extracted folder. You can move the folder only if you keep
   `data\` with it (or move the whole folder while the hub is stopped).

The hub starts on `http://127.0.0.1:8099`; the browser HUD is the same as in other
installs. No admin rights are required. The first run binds to localhost; use the setup
wizard's network toggle for phone/LAN access, and the **Allow phone access** firewall
helper if needed:

```text
powershell -ExecutionPolicy Bypass -File "<extracted>\Allow-LAN.ps1"
```

## Add-ons and phone pairing

Both APKs are in `addons\` and are served at `/addons`. Enable the add-ons in setup, then
use **HUD → Add-ons** for the download and pairing QR codes, exactly as in the installed
version. The watch requires the Android app. The signing key situation is documented in
the main README/Android docs.

## Updates

The portable build has no auto-installer (the hub has no install marker, so the HUD's
Check for updates shows the release link rather than a one-click install). To update:

1. Stop the hub (`taskkill` the PID in `data\hub.pid`, or close the console).
2. Extract the new portable ZIP to a new folder.
3. Copy your old `data\` into the new folder, or move the new program files over the old
   folder while keeping `data\` — back up `data\` first.
4. Start it again and check Settings.

The phone can still self-update from the hub's add-on payload; watch updates are manual.

## Limitations

- No Start menu/Desktop shortcuts or automatic startup; run the launcher each time. You
  can create your own shortcut to `Start-Jarvis.cmd`.
- No uninstaller: stop the hub and delete the extracted folder (keep `data\` first if you
  want it).
- No add-on selection page; all add-ons are included and toggled in setup.
- No automatic update install (see above).
- It is not a portable-app in the strict sandboxed sense: the app still runs as your
  Windows user, connects to the network/services you configure, and stores data in the
  folder. Treat the folder's `data\` like the installed data folder.
- The desktop HUD needs WebView2, same as the installed version.
- The test build is unsigned; SmartScreen may warn when starting the bundled Node or
  desktop exe.

The portable ZIP was added as an alternative to the NSIS installer (which could not be
executed in the build environment; see [Audit](AUDIT.md)). It is built from the same
audited staging payload.
