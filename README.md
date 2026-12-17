# Paradox Downloader (source)

Private source for [Paradox Downloader](https://github.com/Paradox-ultra/paradox-downloader).
Rebuilt in v4.3 from the v4.2 release after the original source was lost; see
[docs/AUDIT.md](docs/AUDIT.md) for what was fixed.

- Package: `bot.paradox.downloader.app` (was `bot.paradox.downloader` up to v4.2) · minSdk 26 · targetSdk 35 · Java 17
- UI: Material 3 (Material You colours on Android 12+), RecyclerView with DiffUtil
- Video/audio sites: NewPipe Extractor (progressive streams)

## Layout

| File | What it does |
|---|---|
| `JobStore` | All downloads, in memory, saved to `jobs.json` at most once a second |
| `DownloadService` | Foreground service: queue, workers, progress ticker, notifications |
| `ChunkEngine` | Multi-connection download in 2 MB pieces with a resume journal |
| `Resolver`, `MirrorParser` | Turn a pasted link into downloadable options |
| `MainActivity`, `JobAdapter` | Main screen and download cards |
| `BrowserActivity` | Built-in browser fallback with "Scan links" |
| `UpdateChecker`, `ChannelCard` | Update prompt and WhatsApp channel invite |
| `Link`, `LinkServer`, `ShareService` | Files between the user's own devices over Tailscale (see below) |
| `Devices`, `DevicesPane` | The Devices tab: known devices, browsing, sharing switch |
| `desktop/` | The same for Windows and Linux computers (Go) |

## Files between my devices

Every device runs a small read-only HTTP server on port 47810, bound only to its Tailscale address.
All devices share one 16-character key. The key is never sent: requests carry an HMAC-SHA256 over the
method, target address, path and time, and `/v1/ping` proves the key with a nonce. There is no
endpoint that changes anything. Phones share only their storage; computers share what the user
running the program can read.

`Link.java` and `desktop/proto.go` must stay in step. `go test ./...` in `desktop/` covers the
protocol, and the **devices-test** job runs the app and the desktop program against each other.

## Building

Push to `main` and the **Build APK** workflow builds and signs the release APK
(artifact on the run). Signing uses four repository secrets:
`PD_KEYSTORE_B64`, `PD_KEYSTORE_PASSWORD`, `PD_KEY_ALIAS`, `PD_KEY_PASSWORD`.
Keep a backup of the keystore: every future update must be signed with it.

Locally: Android Studio, or `gradle :app:assembleRelease` with JDK 17 and the
same values exported as `PD_KEYSTORE` (path), `PD_KEYSTORE_PASSWORD`,
`PD_KEY_ALIAS`, `PD_KEY_PASSWORD`.

## Releasing

1. Bump `versionCode` and `versionName` in `app/build.gradle`.
2. Run **Build APK** with *publish* ticked. The run prints a temporary link and the SHA-256.
3. In the public repo, create the release with `versionCode: N` in its notes
   (the in-app update check reads it), then run **Attach release asset** with
   that link, the file name and the SHA-256.
