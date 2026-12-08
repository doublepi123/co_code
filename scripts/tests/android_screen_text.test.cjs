const { test } = require("node:test");
const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const { join } = require("node:path");
const { formatScreen } = require("../../app/src/main/assets/android-screen-text.cjs");

// A real android_inspect of the Settings home page on the API 35 emulator.
const settings = JSON.parse(readFileSync(join(__dirname, "fixtures/settings-inspect.json"), "utf8"));

test("a real screen becomes a few numbered lines", () => {
  const { text } = formatScreen(settings);
  const lines = text.split("\n");
  assert.match(lines[0], new RegExp(`^snapshot ${settings.snapshot} · com\\.android\\.settings`));
  assert.ok(lines.some((line) => line === "-- top") && lines.some((line) => line === "-- middle"), text);
  // Each tappable row carries the text inside it, so its children are not listed separately.
  const network = lines.find((line) => line.includes("Network & internet"));
  assert.match(network, /^\[\d+\] tap "Network & internet · .+" @\d+,\d+$/);
  const titles = settings.nodes.filter((node) => node.text === "Network & internet");
  assert.ok(titles.every((node) => !lines.some((line) => line.startsWith(`[${node.id}] `))), "folded title listed again");
  assert.ok(text.length * 3 < JSON.stringify(settings).length, `${text.length} chars vs ${JSON.stringify(settings).length}`);
});

test("only what changed is marked new, and long screens page", () => {
  const first = formatScreen(settings);
  assert.ok(!first.text.includes("\n+"), "the first screen has nothing to compare with");
  const changed = structuredClone(settings);
  const row = changed.nodes.find((node) => node.text === "Battery");
  row.text = "Battery saver on";
  const second = formatScreen(changed, { previous: first.state });
  const marked = second.text.split("\n").filter((line) => line.startsWith("+"));
  assert.equal(marked.length, 1, second.text);
  assert.match(marked[0], /Battery saver on/);

  const long = {
    snapshot: "s", windows: [{ id: 1, package: "p", active: true, bounds: [0, 0, 1000, 2000] }],
    nodes: Array.from({ length: 200 }, (_, id) => ({ id, window: 1, text: `Item number ${id}`, bounds: [0, id * 10, 1000, id * 10 + 10], actions: ["click"] })),
  };
  const page1 = formatScreen(long).text;
  assert.match(page1, /page 1\/\d+/);
  assert.match(page1, /android_inspect with page=2/);
  const page2 = formatScreen(long, { page: 2 }).text;
  assert.ok(!page2.includes('"Item number 0"') && page2.includes("page 2/"), page2);
});

test("roles, states and passwords", () => {
  const { text } = formatScreen({
    snapshot: "s", windows: [{ id: 1, package: "p", active: true, bounds: [0, 0, 1000, 1000] }],
    nodes: [
      { id: 0, window: 1, class: "EditText", editable: true, redacted: true, actions: ["click", "set_text"], bounds: [0, 400, 100, 500] },
      { id: 1, window: 1, class: "Switch", text: "Wi-Fi", checked: true, actions: ["click"], bounds: [0, 500, 100, 600] },
      { id: 2, window: 1, class: "RecyclerView", actions: ["scroll_forward"], bounds: [0, 0, 1000, 1000] },
      { id: 3, window: 1, class: "Button", text: "Send", disabled: true, actions: ["click", "long_click"], bounds: [0, 900, 100, 1000] },
    ],
  });
  assert.match(text, /\[0\] input password @50,450/);
  assert.match(text, /\[1\] switch "Wi-Fi" on @50,550/);
  assert.match(text, /\[2\] list @500,500/);
  assert.match(text, /-- bottom\n\[3\] button "Send" disabled long-press @50,950/);
});
