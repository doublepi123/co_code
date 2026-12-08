"use strict";

// Turns the bridge's node list into a few compact lines for the model: one numbered element per
// line, grouped by window and screen region, clickable rows merged with the text inside them.

const PAGE_CHARS = 4000;
const LABEL_CHARS = 80;

const roleOf = (node) => {
  const kind = (node.class ?? "").toLowerCase();
  const actions = node.actions ?? [];
  if (node.editable) return "input";
  if ("checked" in node) return /switch|toggle/.test(kind) ? "switch" : /radio/.test(kind) ? "radio" : "checkbox";
  if (/button/.test(kind)) return "button";
  if (actions.includes("click")) return /image/.test(kind) ? "image-button" : "tap";
  if (actions.includes("scroll_forward") || actions.includes("scroll_backward")) return "list";
  if (/image/.test(kind)) return "image";
  return "text";
};

const words = (value) => (value ?? "").replace(/\s+/g, " ").trim();
const ownLabel = (node) => words(node.text) || words(node.description);
const clip = (label) => (label.length > LABEL_CHARS ? label.slice(0, LABEL_CHARS - 1) + "…" : label);
const actionable = (node) => node.editable || (node.actions ?? []).some((action) => action !== "set_text");

/** Text of non-actionable descendants is folded into the nearest clickable ancestor. */
function foldRows(nodes) {
  const byId = new Map(nodes.map((node) => [node.id, node]));
  const folded = new Map();
  const absorbed = new Set();
  for (const node of nodes) {
    if (actionable(node) || !ownLabel(node)) continue;
    for (let parent = byId.get(node.parent); parent; parent = byId.get(parent.parent)) {
      if ((parent.actions ?? []).includes("click")) {
        folded.set(parent.id, [...(folded.get(parent.id) ?? []), ownLabel(node)]);
        absorbed.add(node.id);
        break;
      }
      if (actionable(parent)) break;
    }
  }
  return { folded, absorbed };
}

function regionOf(node, window) {
  const [, top, , bottom] = window?.bounds ?? [0, 0, 0, 0];
  const height = bottom - top;
  if (!node.bounds || height <= 0) return "middle";
  const center = (node.bounds[1] + node.bounds[3]) / 2 - top;
  return center < height * 0.2 ? "top" : center > height * 0.8 ? "bottom" : "middle";
}

function describe(node, folded) {
  const role = roleOf(node);
  const label = clip([...new Set([ownLabel(node), ...(folded.get(node.id) ?? [])].filter(Boolean))].join(" · "));
  const parts = [`[${node.id}] ${role}`];
  if (label) parts.push(JSON.stringify(label));
  if (node.hint && words(node.hint) !== label) parts.push("hint " + JSON.stringify(clip(words(node.hint))));
  if ("checked" in node) parts.push(node.checked ? "on" : "off");
  for (const flag of ["selected", "focused", "disabled", "offscreen"]) if (node[flag]) parts.push(flag);
  if (node.redacted) parts.push("password");
  const actions = node.actions ?? [];
  if (actions.includes("long_click")) parts.push("long-press");
  if (role !== "list" && (actions.includes("scroll_forward") || actions.includes("scroll_backward"))) parts.push("scrollable");
  if (actionable(node) && node.bounds) {
    parts.push(`@${Math.round((node.bounds[0] + node.bounds[2]) / 2)},${Math.round((node.bounds[1] + node.bounds[3]) / 2)}`);
  }
  return { line: parts.join(" "), key: `${node.window}\u0000${role}\u0000${label}` };
}

/**
 * Formats a bridge inspection (`{snapshot, windows, nodes, truncated}`). `previous` is the state
 * returned by the last call; lines that are new since then get a leading `+` when only part of
 * the screen changed. Returns the requested page of text and the state for the next call.
 */
function formatScreen(screen, { page = 1, previous = null } = {}) {
  const windows = new Map((screen.windows ?? []).map((window) => [window.id, window]));
  const { folded, absorbed } = foldRows(screen.nodes);
  const active = (screen.windows ?? []).find((window) => window.active) ?? screen.windows?.[0];
  const regionOrder = { top: 0, middle: 1, bottom: 2 };
  const windowOrder = new Map((screen.windows ?? []).map((window, index) => [window.id, index]));
  const entries = screen.nodes.filter((node) => !absorbed.has(node.id))
    .map((node) => ({ node, region: regionOf(node, windows.get(node.window)), ...describe(node, folded) }))
    .sort((a, b) => (windowOrder.get(a.node.window) ?? 0) - (windowOrder.get(b.node.window) ?? 0) ||
      regionOrder[a.region] - regionOrder[b.region]);
  const keys = new Set(entries.map((entry) => entry.key));
  const comparable = previous && previous.package === active?.package;
  const fresh = comparable ? entries.filter((entry) => !previous.keys.has(entry.key)).length : 0;
  const mark = comparable && fresh > 0 && fresh < entries.length;

  const lines = [];
  let heading = null;
  for (const entry of entries) {
    const window = windows.get(entry.node.window);
    const section = (windows.size > 1 ? `window ${window?.package ?? "?"} (${window?.type ?? "?"})` + " / " : "") + entry.region;
    if (section !== heading) {
      lines.push(`-- ${section}`);
      heading = section;
    }
    lines.push((mark && !previous.keys.has(entry.key) ? "+" : "") + entry.line);
  }

  const pages = [];
  let current = [];
  let size = 0;
  for (const line of lines) {
    if (size + line.length + 1 > PAGE_CHARS && current.length > 0) {
      pages.push(current);
      current = [];
      size = 0;
    }
    current.push(line);
    size += line.length + 1;
  }
  if (current.length > 0 || pages.length === 0) pages.push(current);

  const shown = Math.min(Math.max(page, 1), pages.length);
  const title = active ? ` · ${active.package}${active.title ? " " + JSON.stringify(active.title) : ""}` : "";
  const header = `snapshot ${screen.snapshot}${title}` + (pages.length > 1 ? ` · page ${shown}/${pages.length}` : "");
  const footer = [];
  if (shown < pages.length) footer.push(`… ${pages.length - shown} more page(s): android_inspect with page=${shown + 1}`);
  if (screen.truncated) footer.push("… the tree was cut short; use android_screenshot");
  if (entries.length === 0) footer.push("(no readable elements; this app may draw its own UI: use observe=screenshot)");
  return {
    text: [header, ...pages[shown - 1], ...footer].join("\n"),
    state: { package: active?.package, keys },
  };
}

module.exports = { formatScreen };
