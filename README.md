# Orvansi Bridge

Native Android utility (`minSdk 26`, `targetSdk 34`, Kotlin + Jetpack Compose) engineered to move massive multi-thousand-line code blocks from **Google Gemini** (`com.google.android.apps.bard` / `com.google.android.googlequicksearchbox`) straight into **Termux** (`com.termux`) using private internal disk storage (`filesDir/payloads/active_payload.txt`)—with zero system-buffer IPC calls.

## Architecture

- **Private Storage Vault (`PayloadVault`)** — Streams UTF-8 payloads directly to `context.filesDir/payloads/active_payload.txt` via buffered I/O (`BufferedWriter` / `BufferedReader`) and atomic temp-rename. Multi-byte UTF-8 characters and UTF-16 surrogate pairs are never split across chunk boundaries.
- **Accessibility Capture Engine (`GeminiCodeCaptureService` + `CodeBlockExtractor`)** — Listens for `TYPE_VIEW_CLICKED` Copy / Copy code button events, climbs to the enclosing code-block container, extracts exact raw indentation and newlines via DFS traversal, and strips UI chrome labels.
- **Share Fallback (`ShareReceiverActivity`)** — Handles `ACTION_SEND` (`text/plain` and `text/*` streams) directly into `active_payload.txt`.
- **Floating Paste Overlay (`FloatingPasteOverlay`)** — Draggable pitch-black matte pill rendered via `WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY` (no `SYSTEM_ALERT_WINDOW` permission required), highlighting when `com.termux` is in the foreground.
- **Dual-Path Termux Injection Engine**
  1. **Primary Path (`OrvansiBridgeIme`)** — Minimal compact `InputMethodService` streaming `active_payload.txt` in configurable `512–4096 byte` chunks (default `2048 B`) with adaptive micro-delays (`5–60 ms`, default `20 ms`) via `currentInputConnection.commitText(chunk, 1)`.
  2. **Turbo Mode (`TermuxTurboBridge` + `TermuxResultReceiver`)** — Optional toggle writing a temporary shared Downloads handoff file and invoking `com.termux.RUN_COMMAND` to copy directly into Termux home and unlink the handoff file immediately.
  3. **Standard Editable Field Fallback** — Direct `ACTION_SET_TEXT` insertion at cursor position for normal text fields (`<= 256 KB`).
- **Automatic Post-Paste Wipe** — Immediately truncates and deletes `active_payload.txt` after injection completes successfully.
- **Diagnostics Dashboard (`MainActivity`)** — Matte-black Jetpack Compose screen with live Accessibility, IME, and Termux readiness checks, vault byte/line readout, manual **Wipe Now**, Turbo toggle, chunk size/delay sliders, and metadata-only activity log.

## Setup in Termux (Optional Turbo Mode)

```bash
termux-setup-storage
mkdir -p ~/.termux
echo "allow-external-apps=true" >> ~/.termux/termux.properties
termux-reload-settings
```

## Build & Verify

```bash
gradle testDebugUnitTest assembleDebug
```
