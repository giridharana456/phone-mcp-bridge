require("dotenv").config();
const http = require("http");
const express = require("express");
const { WebSocketServer } = require("ws");
const { v4: uuidv4 } = require("uuid");

const VERSION = "0.2.0";
const PORT = Number(process.env.PORT || 3000);
const PHONE_DEVICE_TOKEN = process.env.PHONE_DEVICE_TOKEN || "";
const MCP_API_KEY = process.env.MCP_API_KEY || "";
const COMMAND_TIMEOUT_MS = Number(process.env.COMMAND_TIMEOUT_MS || 15000);
// Guarded actions (risky taps / typing) may wait on the phone for the owner's Allow up to 45s.
const APPROVAL_WAIT_MS = 45_000;
const GUARDED_TIMEOUT_MS = Math.max(COMMAND_TIMEOUT_MS, APPROVAL_WAIT_MS + COMMAND_TIMEOUT_MS);
const STARTED_AT = Date.now();

if (!PHONE_DEVICE_TOKEN) {
  console.warn("[WARN] PHONE_DEVICE_TOKEN is empty. Set it in .env before exposing this server.");
}

const app = express();
app.use(express.json({ limit: "2mb" }));

// Minimal request log: method, path (never the query string, headers or body), status, duration.
app.use((req, res, next) => {
  const started = Date.now();
  res.on("finish", () => {
    console.log(`[HTTP] ${req.method} ${req.path} ${res.statusCode} ${Date.now() - started}ms`);
  });
  next();
});

// Active WebSocket connection to the single Android device
let phoneSocket = null;
let phoneMeta = { connectedAt: null, lastSeenAt: null, deviceName: null };
let lastError = null;

// Pending command promises keyed by command id
const pending = new Map();

function phoneConnected() {
  return Boolean(phoneSocket && phoneSocket.readyState === 1);
}

function sendCommandToPhone(action, params = {}, timeoutMs = COMMAND_TIMEOUT_MS) {
  return new Promise((resolve, reject) => {
    if (!phoneConnected()) {
      return reject(new Error("Phone is not connected to the relay server."));
    }

    const id = uuidv4();
    const timer = setTimeout(() => {
      pending.delete(id);
      reject(new Error(`Timed out waiting for phone response (${action}).`));
    }, timeoutMs);

    pending.set(id, { resolve, reject, timer });
    phoneSocket.send(JSON.stringify({ id, action, params }));
  });
}

function timeoutFor(action) {
  return action === "tap_element" || action === "type_text" ? GUARDED_TIMEOUT_MS : COMMAND_TIMEOUT_MS;
}

// --- MCP Tool Definitions ---
const MCP_TOOLS = [
  {
    name: "get_phone_status",
    description: "Check whether the Android companion app is connected and ready, including whether the screen is locked or a guarded action is waiting for approval.",
    inputSchema: { type: "object", properties: {} }
  },
  {
    name: "get_screen_elements",
    description: "Read visible UI elements (text, description, bounds, clickable/editable flags) from the phone's active screen.",
    inputSchema: {
      type: "object",
      properties: {
        maxNodes: { type: "integer", description: "Maximum number of UI nodes to return (default 80).", default: 80 }
      }
    }
  },
  {
    name: "tap_element",
    description: "Tap either a UI element matching text/content description, or exact screen coordinates (x, y). Taps on risky words (pay, buy, delete...) wait for the owner's Allow on the phone.",
    inputSchema: {
      type: "object",
      properties: {
        text: { type: "string", description: "Visible text or content description to match and tap." },
        x: { type: "number", description: "X coordinate in pixels (used if text is omitted)." },
        y: { type: "number", description: "Y coordinate in pixels (used if text is omitted)." }
      }
    }
  },
  {
    name: "swipe",
    description: "Perform a swipe gesture on the phone screen.",
    inputSchema: {
      type: "object",
      properties: {
        startX: { type: "number" },
        startY: { type: "number" },
        endX: { type: "number" },
        endY: { type: "number" },
        durationMs: { type: "integer", default: 300 }
      },
      required: ["startX", "startY", "endX", "endY"]
    }
  },
  {
    name: "type_text",
    description: "Type text into the currently focused editable field on the phone. Text containing risky words waits for the owner's Allow on the phone.",
    inputSchema: {
      type: "object",
      properties: {
        text: { type: "string", description: "Text to insert into the focused input field." }
      },
      required: ["text"]
    }
  },
  {
    name: "global_action",
    description: "Trigger a system navigation action on the phone.",
    inputSchema: {
      type: "object",
      properties: {
        action: { type: "string", enum: ["back", "home", "recents", "notifications"] }
      },
      required: ["action"]
    }
  },
  {
    name: "open_app",
    description: "Launch an installed Android app by its package name (e.g., com.android.settings). Blocked apps are refused.",
    inputSchema: {
      type: "object",
      properties: { packageName: { type: "string" } },
      required: ["packageName"]
    }
  },
  {
    name: "get_foreground_app",
    description: "Return the package name of the app currently in the foreground on the phone.",
    inputSchema: { type: "object", properties: {} }
  },
  {
    name: "wait_for_text",
    description: "Wait until text appears on the phone screen (e.g., after opening an app or tapping). Polls the screen every 500 ms up to timeoutMs.",
    inputSchema: {
      type: "object",
      properties: {
        text: { type: "string", description: "Text to wait for (case-insensitive substring)." },
        timeoutMs: { type: "integer", description: "Maximum wait in ms (default 10000, max 60000).", default: 10000 }
      },
      required: ["text"]
    }
  },
  {
    name: "run_sequence",
    description: "Run several tools in order on the phone, stopping at the first error. Useful for multi-step tasks like open_app, wait_for_text, tap_element, type_text.",
    inputSchema: {
      type: "object",
      properties: {
        steps: {
          type: "array",
          maxItems: 15,
          items: {
            type: "object",
            properties: {
              tool: { type: "string", description: "Tool name, e.g. tap_element" },
              arguments: { type: "object", description: "Arguments for that tool" }
            },
            required: ["tool"]
          }
        }
      },
      required: ["steps"]
    }
  },
  {
    name: "get_recent_commands",
    description: "List recent command history recorded on the phone (action, ok, error, durationMs, at).",
    inputSchema: { type: "object", properties: {} }
  },
  {
    name: "clear_guard",
    description: "On the phone (owner side), forget any 'allow all this task' trust and cancel a pending guarded approval. Can be called from the app bubble Stop button too.",
    inputSchema: { type: "object", properties: {} }
  }
];

async function executeTool(name, args = {}) {
  switch (name) {
    case "get_phone_status": {
      const base = {
        connected: phoneConnected(),
        version: VERSION,
        ...phoneMeta,
        lastError
      };
      if (phoneConnected()) {
        try {
          const extra = await sendCommandToPhone("get_phone_status", {});
          return { ...base, ...extra };
        } catch (err) {
          return { ...base, lastError: err.message };
        }
      }
      return base;
    }
    case "get_screen_elements":
      return await sendCommandToPhone("get_screen_elements", { maxNodes: args.maxNodes || 80 });
    case "tap_element":
      return await sendCommandToPhone("tap_element", args, timeoutFor("tap_element"));
    case "swipe":
      return await sendCommandToPhone("swipe", args);
    case "type_text":
      return await sendCommandToPhone("type_text", args, timeoutFor("type_text"));
    case "global_action":
      return await sendCommandToPhone("global_action", args);
    case "open_app":
      return await sendCommandToPhone("open_app", args);
    case "get_foreground_app":
      return await sendCommandToPhone("get_foreground_app", {});
    case "get_recent_commands":
      return await sendCommandToPhone("get_recent_commands", {});
    case "clear_guard":
      return await sendCommandToPhone("clear_guard", {});
    case "wait_for_text": {
      const needle = String(args.text || "").trim();
      if (!needle) throw new Error("wait_for_text needs a non-empty text.");
      const timeout = Math.min(Math.max(Number(args.timeoutMs || 10000), 500), 60000);
      const started = Date.now();
      let lastPackage = null;
      while (Date.now() - started < timeout) {
        const screen = await sendCommandToPhone("get_screen_elements", { maxNodes: 120 });
        lastPackage = screen.packageName || lastPackage;
        const found = (screen.elements || []).some((el) =>
          (el.text || "").toLowerCase().includes(needle.toLowerCase()) ||
          (el.contentDescription || "").toLowerCase().includes(needle.toLowerCase())
        );
        if (found) return { found: true, text: needle, waitedMs: Date.now() - started, packageName: lastPackage };
        await new Promise((r) => setTimeout(r, 500));
      }
      return { found: false, text: needle, waitedMs: Date.now() - started, packageName: lastPackage };
    }
    case "run_sequence": {
      const steps = Array.isArray(args.steps) ? args.steps.slice(0, 15) : [];
      if (steps.length === 0) throw new Error("run_sequence needs a non-empty steps array.");
      const results = [];
      for (let i = 0; i < steps.length; i++) {
        const step = steps[i] || {};
        if (!step.tool || typeof step.tool !== "string") {
          results.push({ step: i, tool: null, ok: false, error: "Missing tool name" });
          break;
        }
        if (step.tool === "run_sequence") {
          results.push({ step: i, tool: step.tool, ok: false, error: "Nested run_sequence is not allowed" });
          break;
        }
        try {
          const out = await executeTool(step.tool, step.arguments || {});
          if (out && out.found === false && step.tool === "wait_for_text") {
            results.push({ step: i, tool: step.tool, ok: false, error: `Text not found: ${out.text}`, result: out });
            break;
          }
          results.push({ step: i, tool: step.tool, ok: true, result: out });
        } catch (err) {
          results.push({ step: i, tool: step.tool, ok: false, error: err.message });
          break;
        }
      }
      const ok = results.every((r) => r.ok);
      return { ok, completed: results.filter((r) => r.ok).length, total: steps.length, results };
    }
    default:
      throw new Error(`Unknown tool: ${name}`);
  }
}

// --- Landing + Health Check ---
app.get("/", (_req, res) => {
  res.json({
    service: "phone-mcp-bridge",
    version: VERSION,
    mcpEndpoint: "/mcp",
    health: "/health"
  });
});

app.get("/health", (_req, res) => {
  res.json({
    ok: true,
    service: "phone-mcp-bridge",
    version: VERSION,
    uptimeSeconds: Math.round((Date.now() - STARTED_AT) / 1000),
    phoneConnected: phoneConnected(),
    deviceName: phoneMeta.deviceName,
    lastSeenAt: phoneMeta.lastSeenAt
  });
});

// --- MCP Streamable HTTP Endpoint (JSON-RPC 2.0) ---
app.post("/mcp", async (req, res) => {
  if (MCP_API_KEY) {
    const auth = req.headers.authorization || "";
    if (auth !== `Bearer ${MCP_API_KEY}`) {
      return res.status(401).json({
        jsonrpc: "2.0",
        id: req.body?.id ?? null,
        error: { code: -32001, message: "Unauthorized" }
      });
    }
  }

  const { jsonrpc, id, method, params } = req.body || {};
  if (jsonrpc !== "2.0" || !method) {
    return res.status(400).json({
      jsonrpc: "2.0",
      id: id ?? null,
      error: { code: -32600, message: "Invalid JSON-RPC 2.0 request" }
    });
  }

  try {
    if (method === "initialize") {
      return res.json({
        jsonrpc: "2.0",
        id,
        result: {
          protocolVersion: "2024-11-05",
          capabilities: { tools: {} },
          serverInfo: { name: "phone-mcp-bridge", version: VERSION }
        }
      });
    }

    if (method === "notifications/initialized") {
      return res.status(202).end();
    }

    if (method === "ping") {
      return res.json({ jsonrpc: "2.0", id, result: {} });
    }

    if (method === "tools/list") {
      return res.json({ jsonrpc: "2.0", id, result: { tools: MCP_TOOLS } });
    }

    if (method === "tools/call") {
      const toolName = params?.name;
      const toolArgs = params?.arguments || {};
      console.log(`[MCP] tools/call ${toolName}`);
      const output = await executeTool(toolName, toolArgs);
      return res.json({
        jsonrpc: "2.0",
        id,
        result: {
          content: [{ type: "text", text: JSON.stringify(output, null, 2) }],
          isError: false
        }
      });
    }

    return res.json({
      jsonrpc: "2.0",
      id,
      error: { code: -32601, message: `Method not found: ${method}` }
    });
  } catch (err) {
    return res.json({
      jsonrpc: "2.0",
      id,
      result: {
        content: [{ type: "text", text: `Error: ${err.message}` }],
        isError: true
      }
    });
  }
});

// --- HTTP + WebSocket Server ---
const server = http.createServer(app);
const wss = new WebSocketServer({ noServer: true });

server.on("upgrade", (req, socket, head) => {
  const url = new URL(req.url, `http://${req.headers.host}`);
  if (url.pathname !== "/ws/phone") {
    socket.destroy();
    return;
  }

  const token = url.searchParams.get("token") || "";
  if (PHONE_DEVICE_TOKEN && token !== PHONE_DEVICE_TOKEN) {
    console.warn("[WS] Rejected phone connection: bad token");
    socket.write("HTTP/1.1 401 Unauthorized\r\n\r\n");
    socket.destroy();
    return;
  }

  wss.handleUpgrade(req, socket, head, (ws) => {
    wss.emit("connection", ws, req, url);
  });
});

wss.on("connection", (ws, _req, url) => {
  if (phoneSocket && phoneSocket.readyState === 1) {
    phoneSocket.close(1000, "Replaced by newer connection");
  }

  phoneSocket = ws;
  phoneMeta = {
    connectedAt: new Date().toISOString(),
    lastSeenAt: new Date().toISOString(),
    deviceName: url.searchParams.get("device") || "Android Device"
  };
  console.log(`[WS] Phone connected: ${phoneMeta.deviceName}`);

  ws.on("message", (raw) => {
    phoneMeta.lastSeenAt = new Date().toISOString();
    try {
      const msg = JSON.parse(raw.toString());
      if (msg.type === "heartbeat" || msg.type === "event") return;

      const entry = pending.get(msg.id);
      if (!entry) return;
      clearTimeout(entry.timer);
      pending.delete(msg.id);

      if (msg.ok) {
        entry.resolve(msg.result);
      } else {
        lastError = msg.error || "Phone reported an error.";
        entry.reject(new Error(msg.error || "Phone reported an error."));
      }
    } catch (e) {
      console.error("[WS] Failed to parse phone message:", e.message);
    }
  });

  ws.on("close", () => {
    console.log("[WS] Phone disconnected");
    if (phoneSocket === ws) {
      phoneSocket = null;
    }
    for (const [id, entry] of pending.entries()) {
      clearTimeout(entry.timer);
      entry.reject(new Error("Phone disconnected before responding."));
      pending.delete(id);
    }
  });
});

server.listen(PORT, () => {
  console.log(`[MCP] Phone MCP Bridge v${VERSION} listening on http://localhost:${PORT}`);
  console.log(`[MCP] Endpoint: http://localhost:${PORT}/mcp`);
  console.log(`[WS]  Phone relay: ws://localhost:${PORT}/ws/phone?token=<PHONE_DEVICE_TOKEN>`);
});
