# Prompt for Rakazo Coding Agent

Paste the text below into your Rakazo coding agent after pushing this repo to GitHub:

---

Review this `phone-mcp-bridge` mono-repo and prepare it for production:

1. Verify `mcp-server/server.js` syntax and add basic request logging (never log `PHONE_DEVICE_TOKEN` or `MCP_API_KEY`).
2. Add a `GET /` or improved `GET /health` response so cloud hosts (Railway/Render/Fly.io) health-check cleanly.
3. Verify `android-app/` compiles with Gradle 8.9, AGP 8.7.2, Kotlin 2.0.21, `compileSdk = 35`, `minSdk = 26`. Generate the Gradle wrapper (`gradlew`, `gradlew.bat`, `gradle/wrapper/`) if missing.
4. Keep `BLOCKED_PACKAGES` in `PhoneControlService.kt` intact so banking/UPI and password-manager apps remain blocked from remote control.
5. Check `.github/workflows/ci.yml` passes both `mcp-server` and `android-app` jobs, and push the fixes to GitHub.
6. Help me deploy `mcp-server/` using `mcp-server/Dockerfile` and remind me to set `PHONE_DEVICE_TOKEN` (and optional `MCP_API_KEY`) in the host's environment secrets.

---
