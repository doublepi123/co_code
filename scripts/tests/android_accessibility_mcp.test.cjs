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

test("MCP discovery, bounded validation and native round trips", { timeout: 10000 }, async (t) => {
  const directory = mkdtempSync(join(tmpdir(), "cocode-mcp-test-"));
  const script = join(directory, "mcp.cjs");
  copyFileSync(join(__dirname, "../../app/src/main/assets/android-accessibility-mcp.cjs"), script);
  const serverAddress = "cocode-ui-" + randomUUID();
  const socketPath = "\0" + serverAddress;
  writeFileSync(join(directory, "address"), serverAddress);
  const snapshot = randomUUID();
  const calls = [];
  let granted = false;
  // Abstract Unix sockets are Linux-only (Android uses Linux). Still test MCP discovery and
  // fail-closed behavior when the native listener cannot be simulated on the host.
  const native = process.platform === "linux" ? net.createServer((socket) => {
    const reader = readline.createInterface({ input: socket });
    reader.once("line", (line) => {
      const req = JSON.parse(line);
      calls.push(req);
      const result = !granted ? { ok: false, error: "native_grant_required" }
        : req.op === "inspect" ? { ok: true, snapshot, nodes: [{ id: 3, text: "示例" }] }
        : { ok: true };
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
  const responses = reader[Symbol.asyncIterator]();
  let requestId = 0;
  async function send(method, params) {
    const id = ++requestId;
    mcp.stdin.write(JSON.stringify({ jsonrpc: "2.0", id, method, params }) + "\n");
    const reply = JSON.parse((await responses.next()).value);
    assert.equal(reply.id, id);
    return reply;
  }
  const call = (name, args) => send("tools/call", { name, arguments: args });
  assert.equal((await send("initialize", { protocolVersion: "2025-06-18" })).result.protocolVersion, "2025-06-18");
  mcp.stdin.write('{"jsonrpc":"2.0","method":"notifications/initialized"}\n');
  assert.deepEqual((await send("tools/list")).result.tools.map((entry) => entry.name),
    ["android_inspect", "android_click", "android_scroll"]);
  for (const [name, args] of [
    ["android_click", { snapshot, node: -1 }],
    ["android_click", { snapshot, node: 0, x: 1 }],
    ["android_scroll", { snapshot, node: 0, direction: "left" }],
    ["android_inspect", { package: "not.allowed" }],
    ["android_type_text", {}],
  ]) assert.equal((await call(name, args)).error.code, -32602);
  assert.deepEqual(calls, []);

  assert.equal((await call("android_inspect", {})).result.isError, true);
  if (native) {
    assert.deepEqual(calls, [{ op: "inspect" }]);
    granted = true;
    const inspect = (await call("android_inspect", {})).result;
    assert.equal(JSON.parse(inspect.content[0].text).nodes[0].text, "示例");
    await call("android_click", { snapshot, node: 3 });
    await call("android_scroll", { snapshot, node: 3, direction: "backward" });
    assert.deepEqual(calls.slice(-2), [
      { op: "click", snapshot, node: 3 },
      { op: "scroll_backward", snapshot, node: 3 },
    ]);
  }

  mcp.stdin.write("a".repeat(33000) + "\n");
  assert.equal(JSON.parse((await responses.next()).value).error.code, -32700);
  assert.deepEqual((await send("ping")).result, {});
});
