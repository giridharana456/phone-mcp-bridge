// Smoke test: starts the relay server with a fake phone over WebSocket and checks the MCP endpoint end to end.
// Run with: npm test   (no network needed beyond localhost)
const { spawn } = require("child_process");
const path = require("path");
const WebSocket = require("ws");

const PORT = 3999;
const TOKEN = "test-device-token";
const BASE = `http://127.0.0.1:${PORT}`;

function assert(cond, msg) {
  if (!cond) throw new Error("ASSERTION FAILED: " + msg);
}

async function rpc(body) {
  const res = await fetch(`${BASE}/mcp`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  return res.json();
}

async function waitFor(fn, ms = 5000) {
  const start = Date.now();
  while (Date.now() - start < ms) {
    try { if (await fn()) return true; } catch (_) {}
    await new Promise((r) => setTimeout(r, 100));
  }
  return false;
}

async function main() {
  const server = spawn(process.execPath, [path.join(__dirname, "..", "server.js")], {
    env: { ...process.env, PORT: String(PORT), PHONE_DEVICE_TOKEN: TOKEN, MCP_API_KEY: "" },
    stdio: ["ignore", "pipe", "pipe"],
  });
  let log = "";
  server.stdout.on("data", (d) => (log += d));
  server.stderr.on("data", (d) => (log += d));

  try {
    assert(await waitFor(async () => (await fetch(`${BASE}/health`)).ok), "server did not start: " + log);

    let health = await (await fetch(`${BASE}/health`)).json();
    assert(health.ok === true && health.phoneConnected === false, "health before phone connects");

    // Bad token must be rejected.
    await new Promise((resolve) => {
      const bad = new WebSocket(`ws://127.0.0.1:${PORT}/ws/phone?token=wrong`);
      bad.on("error", () => resolve());
      bad.on("open", () => { bad.close(); resolve(); });
    });

    // Fake phone: answers commands.
    const phone = new WebSocket(`ws://127.0.0.1:${PORT}/ws/phone?token=${TOKEN}&device=TestPhone`);
    const seen = [];
    phone.on("message", (raw) => {
      const cmd = JSON.parse(raw.toString());
      if (!cmd.id) return;
      seen.push(cmd.action);
      let result = {};
      if (cmd.action === "get_screen_elements") {
        result = { packageName: "com.android.settings", elements: [{ text: "Wi-Fi", contentDescription: "", clickable: true }] };
      } else if (cmd.action === "tap_element") {
        result = { tappedText: cmd.params.text || "" };
      } else if (cmd.action === "get_phone_status") {
        result = { locked: false, trusted: false, pendingApproval: null };
      }
      phone.send(JSON.stringify({ id: cmd.id, ok: true, result }));
    });
    await new Promise((r) => phone.on("open", r));

    assert(await waitFor(async () => (await (await fetch(`${BASE}/health`)).json()).phoneConnected), "phone did not register");

    const init = await rpc({ jsonrpc: "2.0", id: 1, method: "initialize" });
    assert(init.result?.serverInfo?.name === "phone-mcp-bridge", "initialize");

    const list = await rpc({ jsonrpc: "2.0", id: 2, method: "tools/list" });
    const names = list.result.tools.map((t) => t.name);
    for (const n of ["get_phone_status", "get_screen_elements", "tap_element", "wait_for_text", "run_sequence", "get_recent_commands", "clear_guard"]) {
      assert(names.includes(n), "missing tool " + n);
    }

    const screen = await rpc({ jsonrpc: "2.0", id: 3, method: "tools/call", params: { name: "get_screen_elements", arguments: {} } });
    const screenOut = JSON.parse(screen.result.content[0].text);
    assert(screenOut.packageName === "com.android.settings", "screen elements relayed");

    const waited = await rpc({ jsonrpc: "2.0", id: 4, method: "tools/call", params: { name: "wait_for_text", arguments: { text: "wi-fi", timeoutMs: 1500 } } });
    const waitedOut = JSON.parse(waited.result.content[0].text);
    assert(waitedOut.found === true, "wait_for_text finds Wi-Fi");

    const seq = await rpc({ jsonrpc: "2.0", id: 5, method: "tools/call", params: { name: "run_sequence", arguments: { steps: [{ tool: "get_screen_elements" }, { tool: "tap_element", arguments: { text: "Wi-Fi" } }] } } });
    const seqOut = JSON.parse(seq.result.content[0].text);
    assert(seqOut.ok === true && seqOut.completed === 2, "run_sequence completes both steps");

    const missing = await rpc({ jsonrpc: "2.0", id: 6, method: "tools/call", params: { name: "run_sequence", arguments: { steps: [{ tool: "wait_for_text", arguments: { text: "Nope", timeoutMs: 600 } }, { tool: "get_screen_elements" }] } } });
    const missingOut = JSON.parse(missing.result.content[0].text);
    assert(missingOut.completed === 0, "run_sequence stops at first failing wait");

    const status = await rpc({ jsonrpc: "2.0", id: 7, method: "tools/call", params: { name: "get_phone_status", arguments: {} } });
    const statusOut = JSON.parse(status.result.content[0].text);
    assert(statusOut.connected === true && statusOut.locked === false, "phone status relayed");

    phone.close();
    assert(await waitFor(async () => !(await (await fetch(`${BASE}/health`)).json()).phoneConnected), "phone disconnect noticed");

    const offline = await rpc({ jsonrpc: "2.0", id: 8, method: "tools/call", params: { name: "get_screen_elements", arguments: {} } });
    assert(offline.result.isError === true, "offline phone reports an error");

    console.log("smoke test passed; phone saw:", seen.join(", "));
  } finally {
    server.kill();
  }
}

main().catch((err) => {
  console.error(err.message);
  process.exit(1);
});
