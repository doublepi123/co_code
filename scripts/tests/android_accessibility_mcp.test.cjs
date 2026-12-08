const { test } = require("node:test");
const assert = require("node:assert/strict");
const { mkdtempSync, copyFileSync, writeFileSync, rmSync } = require("node:fs");
const { tmpdir } = require("node:os");
const { join } = require("node:path");
const { spawn } = require("node:child_process");
const { once } = require("node:events");
const { randomUUID } = require("node:crypto");
const net = require("node:net");
const readline = require("node:readline");

test("MCP discovery, validation, native round trips and queued calls", { timeout: 10000 }, async (t) => {
  const directory = mkdtempSync(join(tmpdir(), "cocode-mcp-test-"));
  const script = join(directory, "mcp.cjs");
  copyFileSync(join(__dirname, "../../app/src/main/assets/android-accessibility-mcp.cjs"), script);
  copyFileSync(join(__dirname, "../../app/src/main/assets/android-screen-text.cjs"), join(directory, "android-screen-text.cjs"));
  const serverAddress = "cocode-ui-" + randomUUID();
  const socketPath = "\0" + serverAddress;
  writeFileSync(join(directory, "address"), serverAddress);
  const snapshot = randomUUID();
  const calls = [];
  let enabled = false;
  let releaseFirst;
  const firstHeld = new Promise((resolve) => { releaseFirst = resolve; });
  // Abstract Unix sockets are Linux-only (Android uses Linux). Still test MCP discovery and
  // fail-closed behavior when the native listener cannot be simulated on the host.
  const native = process.platform === "linux" ? net.createServer((socket) => {
    const reader = readline.createInterface({ input: socket });
    reader.once("line", async (line) => {
      const req = JSON.parse(line);
      calls.push(req);
      if (req.op === "tap" && req.x === 1) await firstHeld;
      const result = !enabled ? { ok: false, error: "bridge_disabled" }
        : req.op === "inspect" ? { ok: true, snapshot, nodes: [{ id: 3, text: "示例" }] }
        : req.op === "status" ? { ok: true, accessibility_service: true }
        : req.op === "handoff" ? { ok: true, status: "waiting" }
        : req.op === "screenshot" || req.observe === "screenshot"
          ? { ok: true, image: { mime: "image/jpeg", width: 2, height: 4, screen_width: 4, screen_height: 8, scale: 2, data: "AAEC" } }
        : req.op === "batch" && req.steps[1]?.op === "tap" ? { ok: false, error: "gesture_cancelled", failed_step: 1, steps: [{ ok: true }, { ok: false }] }
        : { ok: true, screen: { snapshot, nodes: [{ id: 4, text: "之后" }] } };
      socket.end(JSON.stringify(result) + "\n");
    });
  }) : null;
  if (native) {
    native.listen(socketPath);
    await once(native, "listening");
    t.after(() => native.close());
  }

  const mcp = spawn(process.execPath, [script], { stdio: ["pipe", "pipe", "inherit"] });
  t.after(() => {
    mcp.kill();
    rmSync(directory, { recursive: true, force: true });
  });
  const reader = readline.createInterface({ input: mcp.stdout });
  const waiting = new Map();
  reader.on("line", (line) => {
    const reply = JSON.parse(line);
    const key = reply.id ?? "null";
    waiting.get(key)?.(reply);
    waiting.delete(key);
  });
  const next = (key) => new Promise((resolve) => waiting.set(key, resolve));
  let requestId = 0;
  function send(method, params) {
    const id = ++requestId;
    const reply = next(id);
    mcp.stdin.write(JSON.stringify({ jsonrpc: "2.0", id, method, params }) + "\n");
    return reply;
  }
  const call = (name, args) => send("tools/call", { name, arguments: args });
  assert.equal((await send("initialize", { protocolVersion: "2025-06-18" })).result.protocolVersion, "2025-06-18");
  mcp.stdin.write('{"jsonrpc":"2.0","method":"notifications/initialized"}\n');
  assert.deepEqual((await send("tools/list")).result.tools.map((entry) => entry.name), [
    "android_inspect", "android_screenshot", "android_click", "android_long_click", "android_scroll",
    "android_set_text", "android_tap", "android_swipe", "android_global_action", "android_launch_app",
    "android_open_url", "android_start_activity", "android_share_text",
    "android_actions", "android_list_apps", "android_collect", "android_clipboard_get", "android_clipboard_set",
    "android_handoff", "android_status",
  ]);
  for (const [name, args] of [
    ["android_click", { node: -1 }],
    ["android_click", { node: 1.5 }],
    ["android_click", { node: 0, x: 1 }],
    ["android_scroll", { node: 0, direction: "left" }],
    ["android_set_text", { node: 0 }],
    ["android_tap", { x: -1, y: 0 }],
    ["android_swipe", { x1: 0, y1: 0, x2: 1 }],
    ["android_global_action", { action: "reboot" }],
    ["android_launch_app", { package: "" }],
    ["android_inspect", { package: "not.allowed" }],
    ["android_type_text", {}],
    ["android_click", { node: 0, observe: "video" }],
    ["android_screenshot", { full_resolution: "yes" }],
    ["android_actions", { steps: [] }],
    ["android_actions", { steps: Array.from({ length: 21 }, () => ({ action: "wait", ms: 1 })) }],
    ["android_actions", { steps: [{ action: "click" }] }],
    ["android_actions", { steps: [{ action: "explode" }] }],
    ["android_actions", { steps: [{ action: "wait", ms: 5001 }] }],
    ["android_actions", { steps: [{ action: "click", node: 1, observe: "nodes" }] }],
    ["android_actions", { steps: [{ action: "global_action", button: "reboot" }] }],
    ["android_actions", { steps: [{ action: "inspect" }] }],
    ["android_inspect", { format: "xml" }],
    ["android_inspect", { page: 0 }],
    ["android_open_url", { url: "" }],
    ["android_start_activity", { extras: [{ key: "n", type: "int", value: 2 ** 31 }] }],
    ["android_start_activity", { extras: [{ key: "n", type: "long", value: "1" }] }],
    ["android_start_activity", { extras: [{ key: "n", type: "bool", value: true, extra: 1 }] }],
    ["android_start_activity", { categories: [""] }],
    ["android_share_text", { text: "" }],
    ["android_clipboard_set", {}],
    ["android_collect", { max_pages: 16 }],
    ["android_handoff", { wait_seconds: 46 }],
    ["android_handoff", { reason: "x".repeat(201) }],
    ["android_set_text", { text: "a", submit: "yes" }],
  ]) assert.equal((await call(name, args)).error.code, -32602, name);
  assert.deepEqual(calls, []);

  assert.equal((await call("android_inspect", {})).result.isError, true);
  if (native) {
    assert.deepEqual(calls, [{ op: "inspect", all_windows: false }]);
    enabled = true;
    const inspect = (await call("android_inspect", { all_windows: true })).result;
    assert.equal(inspect.content[0].text, `snapshot ${snapshot}\n-- middle\n[3] text "示例"`);
    assert.equal(JSON.parse((await call("android_inspect", { format: "json" })).result.content[0].text).nodes[0].text, "示例");
    // Actions return the settled screen as text, so the next step needs no separate inspection.
    const clicked = (await call("android_click", { node: 3 })).result;
    assert.deepEqual(clicked.content[0].text.split("\n"), ['{"ok":true}', `snapshot ${snapshot}`, "-- middle", '[4] text "之后"']);
    await call("android_scroll", { snapshot, node: 3, direction: "backward", observe: "none" });
    await call("android_set_text", { text: "你好" });
    await call("android_global_action", { action: "home" });
    await call("android_launch_app", { package: "com.example.app" });
    assert.deepEqual(calls.slice(-6), [
      { op: "inspect", all_windows: false },
      { op: "node", action: "click", node: 3, observe: "nodes" },
      { op: "node", action: "scroll_backward", node: 3, snapshot, observe: "none" },
      { op: "node", action: "set_text", text: "你好", observe: "nodes" },
      { op: "global", action: "home", observe: "nodes" },
      { op: "launch", package: "com.example.app", observe: "nodes" },
    ]);

    const image = (await call("android_screenshot", { full_resolution: true })).result;
    assert.deepEqual(calls.at(-1), { op: "screenshot", full_resolution: true });
    assert.deepEqual(image.content[0], { type: "image", data: "AAEC", mimeType: "image/jpeg" });
    assert.deepEqual(JSON.parse(image.content[1].text), {
      ok: true, image: { width: 2, height: 4, screen_width: 4, screen_height: 8, scale: 2 },
    });
    const observed = (await call("android_tap", { x: 9, y: 9, observe: "screenshot" })).result;
    assert.equal(observed.content[0].type, "image");
    assert.equal(observed.isError, undefined);

    // Several steps in one call: node steps take the call's snapshot unless they carry their own.
    const batch = (await call("android_actions", {
      snapshot,
      steps: [
        { action: "click", node: 3 },
        { action: "set_text", node: 5, text: "批量", snapshot: "other" },
        { action: "wait", ms: 200 },
        { action: "global_action", button: "back" },
      ],
    })).result;
    assert.deepEqual(calls.at(-1), {
      op: "batch",
      observe: "nodes",
      steps: [
        { op: "node", action: "click", node: 3, snapshot },
        { op: "node", action: "set_text", text: "批量", node: 5, snapshot: "other" },
        { op: "wait", ms: 200 },
        { op: "global", action: "back" },
      ],
    });
    assert.match(batch.content[0].text, /\[4\] text "之后"$/);
    const failed = (await call("android_actions", { steps: [{ action: "wait", ms: 0 }, { action: "tap", x: 1, y: 1 }] })).result;
    assert.equal(failed.isError, true);
    assert.equal(JSON.parse(failed.content[0].text).failed_step, 1);

    // Intents, clipboard, typing with submit, collecting, handoff and status reach the native side as such.
    await call("android_open_url", { url: "https://example.com/a", package: "com.example.browser" });
    await call("android_start_activity", {
      action: "android.intent.action.INSERT", data: "content://com.android.calendar/events",
      extras: [{ key: "title", type: "string", value: "会议" }, { key: "beginTime", type: "long", value: 1796750235000 }],
    });
    await call("android_share_text", { text: "hello", observe: "none" });
    await call("android_clipboard_get", {});
    await call("android_clipboard_set", { text: "复制" });
    await call("android_set_text", { node: 2, text: "搜索", submit: true });
    await call("android_collect", { max_pages: 3 });
    const handoff = (await call("android_handoff", { reason: "请输入验证码", wait_seconds: 5 })).result;
    assert.equal(JSON.parse(handoff.content[0].text).status, "waiting");
    await call("android_status", {});
    assert.deepEqual(calls.slice(-9), [
      { op: "open_url", url: "https://example.com/a", package: "com.example.browser", observe: "nodes" },
      {
        op: "intent", action: "android.intent.action.INSERT", data: "content://com.android.calendar/events",
        extras: [{ key: "title", type: "string", value: "会议" }, { key: "beginTime", type: "long", value: 1796750235000 }], observe: "nodes",
      },
      { op: "share", text: "hello", observe: "none" },
      { op: "clipboard" },
      { op: "clipboard", text: "复制" },
      { op: "node", action: "set_text", text: "搜索", submit: true, node: 2, observe: "nodes" },
      { op: "collect", max_pages: 3, observe: "nodes" },
      { op: "handoff", reason: "请输入验证码", wait_ms: 5000, observe: "nodes" },
      { op: "status" },
    ]);

    // A second call made while the first is pending waits for it instead of failing.
    const first = call("android_tap", { x: 1, y: 2 });
    const second = call("android_swipe", { x1: 0, y1: 0, x2: 5, y2: 5, duration_ms: 200 });
    // The ping reply proves the adapter has already read the second call while the first is held.
    assert.deepEqual((await send("ping")).result, {});
    releaseFirst();
    assert.equal((await first).result.isError, undefined);
    assert.equal((await second).result.isError, undefined);
    assert.deepEqual(calls.slice(-2), [
      { op: "tap", x: 1, y: 2, observe: "nodes" },
      { op: "swipe", x1: 0, y1: 0, x2: 5, y2: 5, duration_ms: 200, observe: "nodes" },
    ]);
  }

  const tooLarge = next("null");
  mcp.stdin.write("a".repeat(1024 * 1024 + 1) + "\n");
  assert.equal((await tooLarge).error.code, -32700);
  assert.deepEqual((await send("ping")).result, {});
});
