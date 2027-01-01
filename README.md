# Phone MCP Bridge

A self-hosted bridge that lets Gemini (via Custom Connectors / remote MCP) and Rakazo read your Android phone's screen and execute commands you ask for — tapping, swiping, typing, navigating and opening apps — over one authenticated `/mcp` endpoint.

```
Gemini / Rakazo ──HTTPS (MCP JSON-RPC)──▶ mcp-server (Node.js) ◀──WSS (WebSocket)── android-app (Kotlin)
                                              │                                          │
                                              └─ Tools: get_phone_status,               └─ AccessibilityService
                                                 get_screen_elements, tap_element,          reads the UI hierarchy,
                                                 swipe, type_text, global_action,           performs gestures, guards
                                                 open_app, get_foreground_app,              risky taps and typing
                                                 wait_for_text, run_sequence,
                                                 get_recent_commands, clear_guard
```

Gemini Live screen sharing is separate: it is for visual voice guidance, not remote tap execution. Every remote tap/type goes through this bridge.

## Contents
- `mcp-server/` — Express + WebSocket relay with the streamable-HTTP MCP endpoint at `/mcp`, a phone relay at `/ws/phone`, `/health`, request logging (never logs tokens or bodies) and a local smoke test (`npm test`).
- `android-app/` — Kotlin app (Gradle 8.9 wrapper included, AGP 8.7.2, Kotlin 2.0.21, compileSdk 35, minSdk 26).

## Safety features (ported from MuseDive AI and Nix AI)

| Feature | What it does |
| --- | --- |
| **Blocked apps** | `BLOCKED_PACKAGES` in `PhoneControlService.kt` refuses screen reads, taps, typing and app launches while a banking / UPI / password-manager app is in the foreground (add your own packages there). |
| **Action guard + Allow/Deny** | `ActionGuard` flags risky taps and typing (pay, buy, checkout, delete, transfer, subscribe … in EN/JA/ZH/HI). The phone asks first with a notification (Allow / Allow all task / Deny) and the floating bubble, and waits up to 45 s; no answer counts as Deny. |
| **Allow all this task** | The owner can trust guarded actions until the task ends. Stop, lock, disconnect, a new task or `clear_guard` forgets it. |
| **Stop when the screen locks** | Locking the phone cancels a waiting question, forgets Allow-all and refuses commands until unlocked. |
| **Floating status bubble** | An accessibility overlay showing the bridge status with a three-dot working indicator and the last three commands (action, ✓/✕, ms, time — never screen text). Tap for Allow / Allow all / Deny or Stop / Open app; drag anywhere, snaps to the nearer edge; auto-collapses after 8 s. Toggle in the app. |
| **Command stats** | `get_recent_commands` returns the last 20 commands and stats (count, ok, failed, average ms, most-used action). |
| **Auto-enable Accessibility** | With `WRITE_SECURE_SETTINGS` granted over ADB, the "Enable Accessibility Service" button turns the service on itself; otherwise it opens the system settings screen. |

## 1. Run the MCP server

```bash
cd mcp-server
npm install
cp .env.example .env          # set PHONE_DEVICE_TOKEN (and optionally MCP_API_KEY)
npm test                      # local smoke test with a fake phone
npm start
curl http://localhost:3000/health
```

Deploy with `mcp-server/Dockerfile` (Render, Railway, Fly.io, Cloud Run …) and set `PHONE_DEVICE_TOKEN` (and optionally `MCP_API_KEY` as a bearer token on `/mcp`) in the host's environment secrets. Never commit secrets.

Before exposing it publicly, put OAuth 2.0 or a reverse-proxy auth layer in front of `/mcp`.

### Tools
`get_phone_status`, `get_screen_elements`, `tap_element`, `swipe`, `type_text`, `global_action`, `open_app`, `get_foreground_app`, `wait_for_text`, `run_sequence` (up to 15 steps, stops at the first error), `get_recent_commands`, `clear_guard`.

## 2. Android app

1. Build: `cd android-app && ./gradlew assembleDebug` (or download the `phone-mcp-bridge-debug-apk` artifact from the Actions tab).
2. Install the APK, open **Phone MCP Bridge**, enter `wss://<your-domain>/ws/phone` and your `PHONE_DEVICE_TOKEN`, tap **Save & Connect**.
3. Tap **Enable Accessibility Service**. If it opens system settings, turn on **Phone MCP Bridge** (Android 13+: sideloaded APK grayed out → App Info → ⋮ → Allow restricted settings).
   To let the button enable it automatically, grant once over USB:
   ```bash
   adb shell pm grant com.example.phonemcp android.permission.WRITE_SECURE_SETTINGS
   ```
4. Optional switches: **Floating status bubble** (on by default), **Stop when the screen locks** (on by default). Allow Android 13+ notification permission so approval prompts can appear.

## 3. Connect Gemini and Rakazo

- **Gemini**: Gemini Custom Connectors → + Custom → `https://<your-domain>/mcp` → Next → Connect.
- **Rakazo**: add the same `https://<your-domain>/mcp` as a custom MCP server.

## Credits
The safety layer and floating bubble are original Kotlin ported from the author's MuseDive AI and Nix AI apps (no third-party code bundled). Built from an initial starter zip.
