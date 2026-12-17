# RexDroid

Minimal Android client for a [Rex](https://rex.superlogical.com) server. Connects to the server's control WebSocket (`rex.control.v1`), shows sessions and windows as tabs, renders the terminal and sends typed input.

## Download

Grab the APK from the latest release:

[**RexDroid.apk**](https://github.com/ahemyu/RexDroid/releases/latest/download/RexDroid.apk)

The APK is debug-signed and targets Android 8.0+ (API 26). On the phone, allow installing apps from the browser/file manager when prompted.

## Server side

The Rex server listens on its local Unix socket by default, so the phone cannot reach it. For access from anywhere (Wi-Fi and mobile data), use the built-in Tailscale mode.

### Anywhere: tailnet (recommended)

Rex embeds a Tailscale node; Tailscale does not need to be installed on the machine running Rex.

```sh
rex server stop
rex server start --tailscale
```

- First time only: `rex server status` (or the server log) shows a Tailscale sign-in link; open it once in a browser and approve the node. The login persists in Rex's state.
- `rex server status` then shows the node's HTTPS address, typically `https://rex.<your-tailnet>.ts.net`. (`rex server tailscale pair` shows a QR code for the Rex app; RexDroid just needs the URL text.)
- Install Tailscale on the phone from the Play Store and sign in with the same account; the Tailscale VPN just needs to be enabled.
- Enter the `https://...ts.net` address as the Host in RexDroid. It works on mobile data and Wi-Fi, including at home, so one address is enough.
- `--tailscale` on the start command keeps it across server restarts. `rex server tailscale on` also works at runtime but only until the server stops.
- Access is limited by default to the node owner's own devices; no `--allow-anonymous` is needed.
- The host machine must stay awake and online; if it sleeps, the server is unreachable until it wakes.

### Same Wi-Fi only: LAN listener

```sh
rex server stop
rex server start --extra-listen http://0.0.0.0:7297 --allow-anonymous
```

- `--allow-anonymous` gives anyone who can reach port 7297 full terminal access; trusted networks only.
- Phone URL: `http://<host-lan-ip>:7297` (find the IP with `ipconfig getifaddr en0` on macOS).

### Restart note

Both restarts restore sessions and windows (`--restore` is on by default), but programs running inside them are not kept alive.

## Use

1. Install the APK, open RexDroid.
2. On first launch, enter the server URL: the tailnet `https://...ts.net` address for access anywhere, or `http://<lan-ip>:7297` on Wi-Fi only. Scheme/host case, trailing `/` and pasted paths are ignored.
3. Session tabs: one per server session; `+` creates a new session (new shell).
4. Window tabs: windows of the selected session; `+` creates a new window with a shell.
5. Terminal shows the focused terminal block of the active window. Tap and drag to scroll back. In full-screen apps that enable mouse reporting (OpenCode, Codex, vim with `mouse`), dragging forwards mouse-wheel events so the app scrolls its own view.
6. Input row sends the text plus Enter; the key row sends Esc, Tab, Ctrl-C/D/L/Z and the four arrow keys (scroll the row sideways for arrows).
7. `Host` changes the server URL; the app reconnects automatically and resumes on the last session. After network loss or Wi-Fi/mobile handoff it retries on its own (up to every 10 s) and reattaches.

## Build

Requires JDK 21 and an Android SDK with platform 35 and build-tools 36.0.0. Set `JAVA_HOME` and `ANDROID_HOME` (or `sdk.dir` in `local.properties`), then:

```sh
./gradlew :app:assembleDebug
```

APK output: `app/build/outputs/apk/debug/app-debug.apk`.

Unit/integration test against a running Rex server on a TCP listener:

```sh
REX_TEST_URL=http://127.0.0.1:17297 ./gradlew :app:testDebugUnitTest
```

## How it works

- `RexClient.kt`: WebSocket client for `rex.control.v1` (hello/welcome, requests, events, reconnect with token). Uses `session.bootstrap`, `session.attach`, `session.view`, `session.create`, `session.new_window`, `session.focus_window`, `session.own_block`, `com.superlogical.terminal.write`, `.resize`, `.format` (`vt` snapshot, chunked with `blob_read` when large).
- `VtScreen.kt`: small VT100/xterm screen emulator (16/256/truecolor, attributes, scrolling, scrollback, cursor, alt screen) fed with `format: "vt"` output.
- `TerminalView.kt`: custom View that draws the emulator grid in monospace and handles touch scrolling.
- `MainActivity.kt`: programmatic UI (no XML layouts) and polling loop: ~100 ms while output is changing, ~500 ms when idle.

## Limitations

- One terminal block per window is shown (the focused terminal, else the first terminal block); splits with several terminals are not laid out side by side.
- Non-terminal blocks are ignored.
- Full-screen apps using the alternate screen buffer have no server-side scrollback; dragging works when the app accepts mouse-wheel input. Mouse clicks are not forwarded. No terminal-side text selection or clipboard shortcut (long-press paste into the input row works).
