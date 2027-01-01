# Phone MCP Bridge (Starter Kit)

A minimal starter project that lets Gemini interact with your Android phone through a **remote HTTPS MCP (Model Context Protocol) server** connected to a companion Android app using `AccessibilityService`.

```
Gemini Chat  ──HTTPS (MCP JSON-RPC)──▶  mcp-server (Node.js)  ◀──WSS (WebSocket)──  android-app (Kotlin)
                                          │                                              │
                                          └─ Exposes tools: get_screen_elements,         └─ AccessibilityService
                                             tap_element, swipe, type_text,                 executes gestures &
                                             global_action, open_app                        reads UI hierarchy
```

## Contents

- `mcp-server/` — Node.js Express + WebSocket server that exposes an MCP endpoint at `/mcp` and relays commands to your phone over `/ws/phone`.
- `android-app/` — Kotlin Android Studio starter app with `AccessibilityService`, OkHttp WebSocket client, and a simple configuration screen.

---

## 1. Run the MCP Server

```bash
cd mcp-server
npm install
cp .env.example .env
```

Edit `.env` and set strong random values for:
- `PHONE_DEVICE_TOKEN` — secret token used by your Android app to authenticate to `/ws/phone`.
- `MCP_API_KEY` (optional) — if you configure bearer auth / OAuth in front of `/mcp`.

Start the server:

```bash
npm start
```

Check health:

```bash
curl http://localhost:3000/health
```

### Expose Over HTTPS
Gemini requires a public `https://` URL for custom connectors. You can use:
- A cloud host (Render, Railway, Fly.io, Cloud Run, etc.), or
- A temporary tunnel for testing (e.g., Cloudflare Tunnel or ngrok): `ngrok http 3000`

---

## 2. Build & Run the Android App

1. Open `android-app/` in **Android Studio**.
2. Sync Gradle and run the app on your Android phone (Android 8.0 / API 26+).
3. In the app:
   - Enter your server WebSocket URL: `wss://<your-https-domain>/ws/phone`
   - Enter the exact `PHONE_DEVICE_TOKEN` from your server `.env`
   - Tap **Save & Connect**
4. Tap **Open Accessibility Settings**, find **Phone MCP Bridge**, and enable it.
   - Android 13+ note: If you sideloaded the APK and the toggle is grayed out, go to **App Info → ⋮ (top right) → Allow restricted settings**, then try again.

---

## 3. Connect to Gemini as a Custom App

1. Open https://gemini.google.com/customize/connectors
2. Select **+ Custom** (Create custom app).
   - If you don't see **+ Custom**, custom apps aren't available for your account or organization yet (requires an eligible signed-in 18+ account).
3. Paste your public MCP URL: `https://<your-https-domain>/mcp`
4. Under **Additional settings**, add OAuth Client ID and Client secret if you place an OAuth provider in front of the server.
5. Click **Next**, review the exposed actions, and click **Connect**.

Once connected, you can ask things like:
- *"Check if my phone is connected."*
- *"Read what's on my phone screen."*
- *"Open Settings and tap Battery."*

You can disconnect or delete the connector anytime from the **...** menu on the connectors page.

---

## 4. Security Notes (Read Before Deploying!)

- **You control this server:** Gemini warns during setup because custom connectors send data to an external service not reviewed by Google. Only connect servers you own and trust.
- **Protect `/mcp`:** The starter server checks `MCP_API_KEY` if set (via `Authorization: Bearer <key>`). For production internet exposure, put proper OAuth 2.0 / reverse-proxy auth in front of `/mcp`.
- **Keep `BLOCKED_PACKAGES` updated:** `PhoneControlService.kt` includes a sample blocklist (UPI/banking/password-manager placeholders). Add your own sensitive apps so remote commands cannot read or tap inside them.
- **Never auto-approve sensitive actions:** Avoid delegating payments, password entry, account deletions, or OTP screens to remote automation.
