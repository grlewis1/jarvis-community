# Third-party notices

JARVIS Community Edition is built on other people's work. This file lists the main
components and where their licences can be found. It is a summary for a test build, not
legal advice. The full Node.js licence text ships with the bundled runtime at
`node_runtime/LICENSE` (Windows) or `runtime/node-linux/LICENSE` (Linux).

## Bundled runtime

| Component | Use | Licence |
|---|---|---|
| Node.js 26.x | runs the hub and tools | MIT, plus licences of bundled dependencies in the Node.js `LICENSE` file |

## Web HUD

| Component | Use | Licence |
|---|---|---|
| qrcode-generator 1.4.4 (Kazuhiko Arase) | pairing and download QR codes | MIT — see `core/public/vendor/qrcode.LICENSE.txt` |
| System fonts / browser Web Speech APIs | UI typography and optional browser voice | system-provided; not redistributed |

No web fonts, analytics or CDN assets are used.

## Android app

| Component | Licence |
|---|---|
| Kotlin, Kotlin Coroutines, kotlinx.serialization | Apache-2.0 |
| AndroidX Core, Activity, Lifecycle, Compose, Material 3, Wear Compose, Wear Tiles, Wear Complications | Apache-2.0 |
| OkHttp / OkHttp SSE | Apache-2.0 |
| Google Play services Wearable | Android SDK / Google API terms |
| ONNX Runtime Android | MIT |
| Android Open Source Project components | Apache-2.0 |
| openWakeWord models included in the app | Apache-2.0 (see upstream openWakeWord) |

## Windows desktop client

| Component | Licence |
|---|---|
| Tauri 2, wry, tao, and the Rust crates in `Cargo.lock` | MIT and/or Apache-2.0 (per crate) |
| tauri-plugin-single-instance, global-shortcut, log, notification | MIT and/or Apache-2.0 |
| serde, serde_json, sha2, url, windows-sys | MIT and/or Apache-2.0 |
| Microsoft Edge WebView2 Runtime | Microsoft terms; installed by Windows, not bundled |

## Build tools (not redistributed as applications)

| Tool | Used for | Licence |
|---|---|---|
| NSIS 3 | Windows installer | zlib/libpng |
| Inno Setup | not used | — |
| Gradle, Android Gradle Plugin, Android SDK build tools | Android builds | Apache-2.0 / Android SDK terms |
| Rust / Cargo | desktop builds | MIT/Apache-2.0 |

## Not included

- No AI model weights are shipped. You connect your own model endpoints or API keys.
- No DSH binary is shipped. The optional DSH runner uses a DSH installation chosen by
  the owner of the runner machine.
- No ffmpeg binary is shipped. Voice features use an OpenAI-compatible speech endpoint.
- No Home Assistant, MQTT or Frigate software is included.

If you publish this repository publicly, keep this file and the full third-party
licence texts with the release, and review the exact dependency set for the versions
you build.
