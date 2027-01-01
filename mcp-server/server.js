require("dotenv").config();
const http = require("http");
const express = require("express");
const { WebSocketServer } = require("ws");
const { v4: uuidv4 } = require("uuid");

const PORT = Number(process.env.PORT || 3000);
const PHONE_DEVICE_TOKEN = process.env.PHONE_DEVICE_TOKEN || "";
const MCP_API_KEY = process.env.MCP_API_KEY || "";
const COMMAND_TIMEOUT_MS = Number(process.env.COMMAND_TIMEOUT_MS || 15000);

if (!PHONE_DEVICE_TOKEN) {
  console.warn("[WARN] PHONE_DEVICE_TOKEN is empty. Set it in .env before exposing this server.");
}

const app = express();
app.use(express.json({ limit: "2mb" }));

// Active WebSocket connection to the single Android device
let phoneSocket = null;
let phoneMeta = { connectedAt: null, lastSeenAt: null, deviceName: null };

// Pending command promises keyed by command id
const pending = new Map();

function sendCommandToPhone(action, params = {}) {
  return new Promise((resolve, reject) => {
    if (!phoneSocket || phoneSocket.readyState !== 1) {
      return reject(new Error("Phone is not connected to the relay server."));
    }

    const id = uuidv4();
    const timer = setTimeout(() => {
      pending.delete(id);
      reject(new Error(`Timed out waiting for phone response (${action}).`));
    }, COMMAND_TIMEOUT_MS);

    pending.set(id, { resolve, reject, timer });
    phoneSocket.send(JSON.stringify({ id, action, params }));
  });
}

// --- MCP Tool Definitions ---
const MCP_TOOLS = [
  {
    name: "get_phone_status",
    description: "Check whether the Android companion app is connected and ready.",
    inputSchema: { type: "object", properties: {} }
  },
  {
    name: "get_screen_elements",
    description: "Read visible UI elements (text, description, bounds, clickable/editable flags) from the phone's active screen.",
    inputSchema: {
      type: "object",
      properties: {
        maxNodes: {
          type: "integer",
          description: "Maximum number of UI nodes to return (default 80).",
          default: 80
        }
      }
    }
  },
  {
    name: "tap_element",
    description: "Tap either a UI element matching text/content description, or exact screen coordinates (x, y).",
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
    description: "Type text into the currently focused editable field on the phone.",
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
        action: {
          type: "string",
          enum: ["back", "home", "recents", "notifications"]
        }
      },
      required: ["action"]
    }
  },
  {
    name: "open_app",
    description: "Launch an installed Android app by its package name (e.g., com.android.settings).",
    inputSchema: {
      type: "object",
      properties: {
        packageName: { type: "string" }
      },
      required: ["packageName"]
    }
  }
];

async function executeTool(name, args = {}) {
  switch (name) {
    case "get_phone_status":
      return {
        connected: Boolean(phoneSocket && phoneSocket.readyState === 1),
        ...phoneMeta
      };
    case "get_screen_elements":
      return await sendCommandToPhone("get_screen_elements", { maxNodes: args.maxNodes || 80 });
    case "tap_element":
      return await sendCommandToPhone("tap_element", args);
    case "swipe":
      return await sendCommandToPhone("swipe", args);
    case "type_text":
      return await sendCommandToPhone("type_text", args);
    case "global_action":
      return await sendCommandToPhone("global_action", args);
    case "open_app":
      return await sendCommandToPhone("open_app", args);
    default:
      throw new Error(`Unknown tool: ${name}`);
  }
}

// --- Health Check ---
app.get("/health", (_req, res) => {
  res.json({
    ok: true,
    phoneConnected: Boolean(phoneSocket && phoneSocket.readyState === 1),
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
          serverInfo: { name: "phone-mcp-bridge", version: "0.1.0" }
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
      if (msg.type === "heartbeat") return;

      const entry = pending.get(msg.id);
      if (!entry) return;
      clearTimeout(entry.timer);
      pending.delete(msg.id);

      if (msg.ok) {
        entry.resolve(msg.result);
      } else {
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
  console.log(`[MCP] Phone MCP Bridge listening on http://localhost:${PORT}`);
  console.log(`[MCP] Endpoint: http://localhost:${PORT}/mcp`);
  console.log(`[WS]  Phone relay: ws://localhost:${PORT}/ws/phone?token=<PHONE_DEVICE_TOKEN>`);
});
