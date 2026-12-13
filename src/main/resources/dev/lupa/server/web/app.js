"use strict";
// The web screen. The class is the surface: its source is shown, watches are put on its lines, and
// what a run captured is laid over the code. Every piece of the page is built from text nodes, so
// captured values and source text are never run as markup.

let token = null, me = null, timer = null, setup = false;
let apps = [], probes = [];
let view = { name: "home" };          // home | class | all | requests
let cls = null;                        // the open class: { name, source, outline }
let sel = null;                        // selected lines: { from, to }
let runs = [], runsFor = null, runId = null, runMode = "path", scrolledFor = null;
let whose = "mine", drawerTab = "instances", searchTimer = null, dragging = false, painted = "";
const reqs = { app: "", status: "", method: "", q: "", within: "", page: 0, tab: "", frame: 0, list: [], info: null, open: null, loaded: false, failure: "" };
const all = { whose: "everyone", state: "", cls: "", by: "", search: "", shown: 40, picked: new Set() };

const $ = (id) => document.getElementById(id);

function el(tag, className, text) {
  const node = document.createElement(tag);
  if (className) { node.className = className; }
  if (text !== undefined && text !== null) { node.textContent = String(text); }
  return node;
}

function button(className, text, onClick) {
  const node = el("button", className, text);
  node.type = "button";
  if (onClick) { node.addEventListener("click", onClick); }
  return node;
}

// The theme choice is remembered on this device; "system" follows prefers-color-scheme, and
// changing the system setting while on "system" re-themes the screen without a reload.
function themeChoice() {
  try {
    const saved = localStorage.getItem("lupa.theme");
    return saved === "light" || saved === "dark" ? saved : "system";
  } catch (ignored) { return "system"; }
}

function themeDark() {
  const choice = themeChoice();
  if (choice === "light") { return false; }
  if (choice === "dark") { return true; }
  return window.matchMedia("(prefers-color-scheme: dark)").matches;
}

function applyTheme() {
  const choice = themeChoice();
  if (choice === "system") { document.documentElement.removeAttribute("data-theme"); }
  else { document.documentElement.dataset.theme = choice; }
  const toggle = $("theme");
  if (toggle) {
    const label = themeDark() ? "Switch to light theme" : "Switch to dark theme";
    toggle.textContent = themeDark() ? "Light" : "Dark";
    toggle.setAttribute("aria-label", label);
    toggle.title = label;
  }
  for (const node of document.querySelectorAll("[data-theme-choice]")) {
    node.setAttribute("aria-pressed", String(node.getAttribute("data-theme-choice") === choice));
  }
}

function setThemeChoice(choice) {
  try { localStorage.setItem("lupa.theme", choice); } catch (ignored) { /* kept for this visit only */ }
  applyTheme();
}

function icon(path, box) {
  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  svg.setAttribute("viewBox", box || "0 0 20 20");
  svg.setAttribute("aria-hidden", "true");
  const shape = document.createElementNS("http://www.w3.org/2000/svg", "path");
  shape.setAttribute("d", path);
  svg.appendChild(shape);
  return svg;
}

async function api(path, options) {
  const response = await fetch(path, Object.assign({ headers: { Authorization: "Bearer " + token } }, options || {}));
  const text = await response.text();
  let body = null;
  try { body = JSON.parse(text); } catch (ignored) { body = null; }
  if (!response.ok) {
    const failure = new Error(body && body.error ? body.error : "the server answered " + response.status);
    failure.status = response.status;
    throw failure;
  }
  return body;
}

function send(path, method, body) {
  return api(path, { method: method, headers: { Authorization: "Bearer " + token, "Content-Type": "application/json" }, body: body ? JSON.stringify(body) : undefined });
}

const clock = (iso) => { const date = new Date(iso); return isNaN(date) ? String(iso || "") : date.toLocaleTimeString([], { hour12: false }); };
const shortClass = (name) => String(name).split(".").pop();
const currentApp = () => $("app").value;
const mine = (probe) => Boolean(me && probe.createdBy === me.name);
const plural = (count, word) => count.toLocaleString() + " " + word + (count === 1 ? "" : "s");
const appProbes = () => probes.filter((probe) => probe.app === currentApp());

// ---- what a watch is and how it is doing ----

function kind(probe) { return probe.kind === "exception" ? "err" : probe.endLine > probe.line ? "blk" : "mth"; }

function title(probe, short) {
  const name = shortClass(probe["class"]);
  if (probe.kind === "exception") { return short ? "Errors in this class" : "Errors in " + name; }
  if (probe.endLine > probe.line) { return (short ? "Lines " : name + ", lines ") + probe.line + "–" + probe.endLine; }
  if (probe.label) { return short ? "What comes into " + probe.label : name + "." + probe.label; }
  return (short ? "Line " : name + ", line ") + probe.line;
}

// A word for filters and lists, one sentence, and whether the watch is over.
function state(probe) {
  const statuses = probe.agents.map((agent) => agent.status);
  const failed = probe.agents.find((agent) => agent.status === "FAILED");
  const moved = probe.agents.map((agent) => agent.note || "").find((note) => note.includes("watching line"));
  if (probe.status === "EXPIRED") { return { key: "finished", word: "Finished", done: true, text: probe.hits === 0 ? "Nothing ran through it." : probe.ended === "limit" ? "It captured what it was asked to." : "Its time ran out." }; }
  if (probe.agents.length === 0) { return { key: "waiting", word: "Waiting", say: true, text: "Sent to the application. This takes a few seconds. If it stays like this for more than 30 seconds, check that the application shows as running at the top." }; }
  if (statuses.includes("LINE_NOT_FOUND")) { return { key: "problem", word: "Problem", done: true, say: true, text: "There is no code on line " + probe.line + ". This file may differ from what is running." }; }
  if (failed) { return { key: "problem", word: "Problem", done: true, say: true, text: "Could not be applied: " + (failed.note || "the application refused the change") + "." }; }
  if (statuses.every((status) => status === "EXPIRED")) { return { key: "finished", word: "Finished", done: true, text: "It captured what it was asked to." }; }
  const warned = probe.agents.map((agent) => agent.note || "").map((note) => note.split("; ").find((part) => part.startsWith("The condition '"))).find(Boolean);
  if (warned && probe.hits === 0) { return { key: "problem", word: "Check the condition", say: true, text: warned + "." }; }
  if (probe.hits === 0 && statuses.includes("PENDING")) { return { key: "waiting", word: "Waiting", say: true, text: "Installed. The application has not run this class yet, so nothing can be shown. Use the application so this code runs, for example call the endpoint that reaches it. The values appear here by themselves." }; }
  if (probe.hits === 0) { return { key: "ready", word: "Ready", text: moved ? "Ready (" + moved + "). Nothing has run through it yet. Use the application so this code runs." : "Ready. Nothing has run through it yet. Use the application so this code runs." }; }
  return { key: "capturing", word: "Capturing", text: moved || "Capturing." };
}

function left(probe) {
  const seconds = Math.round((new Date(probe.expiresAt) - Date.now()) / 1000);
  return seconds <= 0 ? "" : seconds >= 90 ? Math.round(seconds / 60) + " min left" : seconds + " s left";
}

function counted(probe) { return kind(probe) === "blk" ? probe.hits.toLocaleString() + (probe.hits === 1 ? " line captured" : " lines captured") : plural(probe.hits, "capture"); }

// ---- turning captured events into runs ----

// "name=value  name=value" -> Map. Values may contain spaces: split only before "word=".
function values(text) {
  const map = new Map();
  for (const part of String(text || "").split(/\s{2,}(?=[\w$.()[\]]+=)/)) {
    const cut = part.indexOf("=");
    if (part && cut > 0) { map.set(part.slice(0, cut), part.slice(cut + 1)); }
  }
  return map;
}

const LAMBDA_LINE = /(\([^()]*\)|\b[A-Za-z_]\w*)\s*->/;
const lineOf = (where) => parseInt(String(where).split(":").pop(), 10) || 0;

function buildRuns(probe, events) {
  const list = [];
  let last = null;
  for (const event of events) {
    const id = event.time + "|" + event.agent + "|" + event.location;
    if (probe.kind === "exception") {
      // An error arrives once for every method it passed through: one run, several places.
      const cut = event.text.indexOf(" | ");
      const what = cut < 0 ? event.text : event.text.slice(0, cut);
      const frame = { where: event.location, line: lineOf(event.location), vals: values(cut < 0 ? "" : event.text.slice(cut + 3)) };
      // The same place a second time is the next error of the same kind, not another step of this one.
      if (last && last.agent === event.agent && last.what === what && Math.abs(new Date(event.time) - new Date(last.time)) < 2000
          && !last.frames.some((seen) => seen.where === frame.where)) { last.frames.push(frame); continue; }
      last = { id: id, kind: "err", agent: event.agent, host: event.host, time: event.time, what: what, frames: [frame] };
      list.push(last);
    } else if (probe.endLine > probe.line) {
      // A block reports once per line: one run through it is the lines in the order they ran.
      const frame = { where: event.location, line: lineOf(event.location), vals: values(event.text), lambda: event.location.includes(".lambda:") };
      // The body of a lambda written on the line that calls it reports the same line a second time: it says the lambda was called.
      if (frame.lambda && last && last.agent === event.agent && last.frames[last.frames.length - 1].line === frame.line
          && Math.abs(new Date(event.time) - new Date(last.time)) < 2000) { last.frames[last.frames.length - 1].lambdaCalled = true; continue; }
      if (last && last.agent === event.agent && frame.line > last.frames[last.frames.length - 1].line && Math.abs(new Date(event.time) - new Date(last.time)) < 2000) {
        last.frames.push(frame); last.time = event.time; continue;
      }
      last = { id: id, kind: "blk", agent: event.agent, host: event.host, time: event.time, frames: [frame] };
      list.push(last);
    } else {
      list.push({ id: id, kind: "mth", agent: event.agent, host: event.host, time: event.time, frames: [{ where: event.location, line: lineOf(event.location), vals: values(event.text) }] });
    }
  }
  for (const run of list) { if (run.kind === "blk") { study(run); } }
  return list;
}

// Reads a block run: which line set which value, and the line where a value was set again.
// A line's report shows the values BEFORE that line runs, so a change seen at one line was made by
// the line that ran before it.
function study(run) {
  run.path = run.frames.map((frame) => frame.line);
  run.key = run.path.join(",");
  run.changes = new Map();   // line -> [{ name, value, was }]
  const history = new Map(); // name -> [{ line, value }]
  for (let i = 1; i < run.frames.length; i++) {
    const before = run.frames[i - 1], now = run.frames[i];
    for (const [name, value] of now.vals) {
      if (name === "this" || before.vals.get(name) === value) { continue; }
      const was = before.vals.has(name) ? before.vals.get(name) : null;
      if (!run.changes.has(before.line)) { run.changes.set(before.line, []); }
      run.changes.get(before.line).push({ name: name, value: value, was: was });
      if (!history.has(name)) { history.set(name, []); }
      history.get(name).push({ line: before.line, value: value });
    }
  }
  // The value worth a second look: one that was given a value and then changed more than once.
  run.focal = null;
  for (const [name, steps] of history) {
    if (steps.length >= 3 && (!run.focal || steps.length > run.focal.steps.length)) { run.focal = { name: name, steps: steps, line: steps[steps.length - 1].line }; }
  }
  run.story = run.focal || [...history].map(([name, steps]) => ({ name: name, steps: steps })).sort((a, b) => b.steps.length - a.steps.length)[0] || null;
  const lastChange = [...run.changes.values()].pop();
  run.result = lastChange ? lastChange[lastChange.length - 1] : null;
}

function entry(run) {
  const first = run.frames[0];
  return [...first.vals].filter(([name]) => name !== "this").map(([name, value]) => name + " = " + value).join(", ");
}

const currentRun = () => runs.find((run) => run.id === runId) || null;
const watchOpen = () => (view.name === "class" && view.watchId ? probes.find((probe) => probe.id === view.watchId) : null);

// ---- moving between views ----

function go(next) {
  view = next;
  const hash = next.name === "class" ? "#/class/" + encodeURIComponent(next.className) + (next.watchId ? "/" + encodeURIComponent(next.watchId) : "") : next.name === "all" ? "#/all" : next.name === "requests" ? "#/requests" : next.name === "connect" ? "#/connect" : next.name === "settings" ? "#/settings" : "#/";
  if (location.hash !== hash) { history.pushState(null, "", hash); }
  mount();
}

function fromHash() {
  const parts = location.hash.replace(/^#\/?/, "").split("/").map(decodeURIComponent);
  if (parts[0] === "class" && parts[1]) { return { name: "class", className: parts[1], watchId: parts[2] || null }; }
  if (parts[0] === "all") { return { name: "all" }; }
  if (parts[0] === "requests") { return { name: "requests" }; }
  if (parts[0] === "connect") { return { name: "connect" }; }
  if (parts[0] === "settings") { return { name: "settings" }; }
  return { name: "home" };
}

function remember(className) {
  try {
    const key = "lupa.recent." + currentApp();
    const list = [className].concat(JSON.parse(localStorage.getItem(key) || "[]").filter((name) => name !== className)).slice(0, 6);
    localStorage.setItem(key, JSON.stringify(list));
  } catch (ignored) { /* recent classes are a convenience */ }
}

function recent() {
  let list = [];
  try { list = JSON.parse(localStorage.getItem("lupa.recent." + currentApp()) || "[]"); } catch (ignored) { list = []; }
  for (const probe of appProbes().filter(mine).reverse()) { if (!list.includes(probe["class"])) { list.push(probe["class"]); } }
  return list.slice(0, 6);
}

async function mount() {
  painted = "";
  $("top-finder").classList.toggle("hidden", view.name === "home" || view.name === "settings");
  $("palette").classList.add("hidden");
  if (view.name === "class") {
    sel = null;
    if (!cls || cls.name !== view.className) {
      cls = { name: view.className, source: null, outline: null };
      runs = []; runsFor = null; runId = null;
      remember(view.className);
      loadClass(cls);
    }
    if (runsFor !== view.watchId) { runs = []; runsFor = view.watchId; runId = null; runMode = "path"; }
    await loadRuns();
  }
  if (view.name === "requests") { await loadRequests(); }
  paint(true);
}

async function loadClass(target) {
  const query = "app=" + encodeURIComponent(currentApp()) + "&class=" + encodeURIComponent(target.name);
  api("/source?" + query).then((source) => { target.source = source; if (cls === target) { painted = ""; paint(); } })
    .catch(() => { target.source = { connected: false }; if (cls === target) { painted = ""; paint(); } });
  for (let attempt = 0; attempt < 10 && cls === target; attempt++) {
    try {
      const outline = await api("/describe?" + query);
      if (outline && !outline.pending) { target.outline = outline; if (cls === target) { painted = ""; paint(); } return; }
    } catch (failure) { target.outline = { error: failure.message }; return; }
    await new Promise((resolve) => setTimeout(resolve, 900));
  }
  if (cls === target && !target.outline) { target.outline = { error: "The application did not answer. Is a copy of it running?" }; painted = ""; paint(); }
}

// What the badge over the code says. The file itself is compared with the running class; the commits,
// when the application reports one, say which versions the two are.
function commitNote(same) {
  const here = cls.source.commit || "";
  const running = (cls.source.running || []).join(", ");
  if (same) {
    if (running && here && !(cls.source.running || []).includes(here)) { return "this file matches what is running (source " + here + ", running " + running + ")"; }
    return (here ? "commit " + here + ", " : "") + "matches what is running";
  }
  if (running && here) { return "this file differs from what is running: source is at " + here + ", running is " + running; }
  return "this file differs from what is running" + (here ? " (commit " + here + ")" : "");
}

async function loadRuns() {
  const probe = watchOpen();
  if (!probe || probe.hits === 0) { runs = []; return; }
  const events = await api("/events?limit=1000&app=" + encodeURIComponent(probe.app) + "&probe=" + encodeURIComponent(probe.id));
  runs = buildRuns(probe, events);
  if (!currentRun() && runs.length) {
    const interesting = [...runs].reverse().find((run) => run.focal);
    runId = (interesting || runs[runs.length - 1]).id;
  }
}

async function refresh() {
  try {
    apps = await api("/apps");
    const select = $("app");
    const before = select.value;
    const names = apps.map((app) => app.app);
    if (names.join("|") !== Array.from(select.options).map((option) => option.value).join("|")) {
      select.replaceChildren();
      for (const name of names) { const option = el("option", null, name); option.value = name; select.appendChild(option); }
      if (names.includes(before)) { select.value = before; }
    }
    probes = await api("/probes");
    if (view.name === "class") { await loadRuns(); }
    if (view.name === "requests") { await loadRequests(); }
    if (connecting()) { await loadFound(); }
    const app = apps.find((candidate) => candidate.app === currentApp());
    const online = app ? app.agents.filter((agent) => agent.online).length : 0;
    $("health").textContent = online === 0 ? "none running" : online + " running";
    $("health").classList.toggle("down", online === 0);
    $("status").textContent = "";
    paint();
    if (!$("drawer").classList.contains("hidden") && drawerTab === "instances") { renderInstances(); }
  } catch (failure) {
    if (failure.status === 401) { signOut("Please sign in again."); return; }
    $("status").textContent = "Lost contact with the server: " + failure.message;
  }
}

// Draws the current view again, but only when what it shows has changed, so that a refresh every
// few seconds does not disturb a selection or a field being typed in.
function paint(force) {
  const signature = JSON.stringify([view, currentApp(), reqs.list.length, reqs.list[0] && reqs.list[0].id, reqs.status, reqs.method, reqs.within, reqs.page, reqs.tab, reqs.frame, reqs.level, reqs.open && reqs.open.id, reqs.info && [reqs.info.capturing, reqs.info.count], reqs.failure, apps.length, connecting() && [found, way, place, joining], whose, runMode, runId, runs.length, all.whose, all.state, all.cls, all.by, all.search, all.shown, [...all.picked],
    sel && [sel.from, sel.to], cls && [cls.name, Boolean(cls.source), Boolean(cls.outline)], appProbes().map((probe) => [probe.id, probe.hits, state(probe).key, left(probe)])]);
  if (signature === painted && !force) { return; }
  painted = signature;
  const typing = !force && document.activeElement && /^(INPUT|SELECT)$/.test(document.activeElement.tagName) && $("view").contains(document.activeElement);
  if (typing && connecting()) { return; }
  if (typing && view.name === "requests") { fill(); return; }
  if (typing && view.name === "settings") { return; }
  if (typing && view.name !== "class") { fill(); return; }
  if (typing) { return; }
  const box = $("view");
  const top = window.scrollY;
  // The three columns of the code page scroll on their own: keep each one where it was.
  const inner = new Map([".rail", ".mid", ".runs", ".codebox"].map((name) => [name, (box.querySelector(name === ".codebox" ? ".cls .codebox" : ".cls " + name) || {}).scrollTop || 0]));
  box.replaceChildren(connecting() ? connectView() : view.name === "class" ? classView() : view.name === "all" ? allView() : view.name === "requests" ? requestsView() : view.name === "settings" ? settingsView() : homeView());
  window.scrollTo(0, top);
  for (const [name, offset] of inner) { const column = box.querySelector(".cls " + name); if (column && offset) { column.scrollTop = offset; } }
  // A capture on a long file: bring the line it came from into view, once per capture.
  if (view.name === "class") {
    const ran = box.querySelector(".crow.ran");
    const mark = view.watchId + "|" + runId + "|" + Boolean(cls && cls.source && cls.source.found);
    if (ran && scrolledFor !== mark) { scrolledFor = mark; ran.scrollIntoView({ block: "center" }); }
  }
}

// Home and All watches keep their search field while typing; only their lists are drawn again.
function fill() {
  if (view.name === "home" && $("home-lists")) { $("home-lists").replaceWith(homeLists()); }
  if (view.name === "requests" && $("req-list")) { $("req-list").replaceWith(requestList()); }
  if (view.name === "all" && $("all-list")) { $("all-list").replaceWith(allList()); }
}

async function stop(probe) {
  try { await send("/probes/" + encodeURIComponent(probe.id), "DELETE"); if (view.watchId === probe.id) { view.watchId = null; runs = []; } all.picked.delete(probe.id); }
  catch (failure) { $("status").textContent = "Could not stop it: " + failure.message; }
  await refresh();
}

async function start(body, className) {
  body.app = currentApp();
  body["class"] = className;
  if (!body.app) { $("status").textContent = "No application is connected yet, so there is nowhere to send this."; return; }
  try {
    const created = await send("/probes", "POST", body);
    sel = null;
    $("status").textContent = "";
    probes = await api("/probes");
    go({ name: "class", className: className, watchId: created.id });
  } catch (failure) { $("status").textContent = "Not started: " + failure.message; }
}

// ---- the search box: open a class ----

function finder(input, palette) {
  const close = () => palette.classList.add("hidden");
  const search = async () => {
    const typed = input.value.trim();
    palette.classList.remove("hidden");
    if (typed.length < 2 || !currentApp()) {
      palette.replaceChildren(el("div", "say", currentApp() ? "Type a few letters of a class name, for example Order. A line or a block also works: OrderService:42 or OrderService:40-58." : "No application is connected yet."));
      return;
    }
    const name = typed.split(":")[0];
    try {
      const names = await api("/classes?app=" + encodeURIComponent(currentApp()) + "&q=" + encodeURIComponent(name.split(".").pop()));
      if (input.value.trim() !== typed) { return; }
      palette.replaceChildren();
      if (names.length === 0) { palette.appendChild(el("div", "say", "The application has not used a class with “" + name + "” in its name yet.")); return; }
      const line = /:(\d+)(?:-(\d+))?$/.exec(typed);
      for (const found of names.slice(0, 12)) {
        const item = button(null, null, () => {
          close();
          input.value = "";
          if (!line) { go({ name: "class", className: found, watchId: null }); return; }
          const body = { kind: "line", line: parseInt(line[1], 10), expr: [] };
          if (line[2] && parseInt(line[2], 10) > body.line) { body.endLine = parseInt(line[2], 10); }
          start(body, found);
        });
        item.append(el("b", null, shortClass(found)), el("span", null, found));
        if (line) { item.appendChild(el("em", null, "watch " + (line[2] ? "lines " + line[1] + "–" + line[2] : "line " + line[1]))); }
        palette.appendChild(item);
      }
    } catch (failure) { palette.replaceChildren(el("div", "say", "Could not search: " + failure.message)); }
  };
  input.addEventListener("focus", search);
  input.addEventListener("input", () => { clearTimeout(searchTimer); searchTimer = setTimeout(search, 180); });
  input.addEventListener("keydown", (event) => {
    if (event.key === "Escape") { close(); input.blur(); }
    if (event.key === "Enter") { const first = palette.querySelector("button"); if (first) { first.click(); } }
  });
}

// ---- a guide for someone who has never used it ----

function guideWanted() {
  let hidden = false;
  try { hidden = localStorage.getItem("lupa.guide") === "done"; } catch (ignored) { hidden = false; }
  return !hidden && !appProbes().some(mine);
}

// Three steps; "at" is the one the person is on now.
function guide(at) {
  const box = el("div", "guide");
  const steps = [
    ["Open a class", "Search for the class you suspect and open it."],
    ["Pick the lines", "Click a line of code, or drag over several lines to take a block. Then press the Watch button that appears under them."],
    ["Make it run", "Use your application so that this code runs. The values show up here, on the lines, by themselves."]
  ];
  steps.forEach((step, index) => {
    const item = el("div", "gstep" + (index + 1 === at ? " now" : index + 1 < at ? " done" : ""));
    const text = el("span");
    text.append(el("b", null, step[0]), el("small", null, step[1]));
    item.append(el("i", null, index + 1 < at ? "✓" : String(index + 1)), text);
    box.appendChild(item);
  });
  const hide = button("small", "Hide", () => { try { localStorage.setItem("lupa.guide", "done"); } catch (ignored) { /* shown again next time */ } painted = ""; paint(true); });
  hide.setAttribute("aria-label", "Hide these steps");
  box.appendChild(hide);
  return box;
}

// ---- home ----

// ---- connecting an application ----

let found = null, way = "jar", place = "machine", joining = null;
const NAMES = {};   // the name typed for each process, kept while the list is drawn again

// The screen for connecting is shown when someone asks for it, and by itself while nothing is connected.
function connecting() { return view.name === "connect" || (view.name === "home" && apps.length === 0); }

async function loadFound() {
  try { found = await api("/discover"); } catch (failure) { found = { refused: failure.message, processes: [] }; }
}

// A program is known by the machine it runs on and its process number there.
function idOf(process) { return (process.host || "") + "#" + process.pid; }

async function join(process) {
  const id = idOf(process);
  const name = (NAMES[id] !== undefined ? NAMES[id] : process.app).trim();
  joining = { id, note: "Connecting " + process.name + "…" };
  paint(true);
  try {
    await send("/discover", "POST", process.host ? { pid: process.pid, app: name, host: process.host } : { pid: process.pid, app: name });
    // On another machine the agent there picks the request up within a few seconds and reports back.
    let problem = "";
    for (let tries = 0; tries < 20 && !problem && !apps.some((app) => app.app === name && app.agents.some((agent) => agent.online && agent.pid === (process.inner || process.pid))); tries++) {
      await new Promise((wait) => setTimeout(wait, 700));
      await refresh();
      if (process.host) {
        await loadFound();
        const there = (found.hosts || []).find((host) => host.id === process.host);
        const now = there && there.processes.find((other) => other.pid === process.pid);
        problem = (now && now.problem) || "";
      }
    }
    if (problem) { throw new Error(problem); }
    $("app").value = name;
    joining = null;
    go({ name: "home" });
  } catch (failure) {
    joining = { id, note: failure.message, failed: true };
    paint(true);
  }
}

// Which instance, if any, is the process in the list: the instances report their process number.
function instanceOf(process) {
  for (const app of apps) {
    for (const agent of app.agents) { if (agent.online && agent.pid === (process.inner || process.pid) && (!(process.at || process.machine) || agent.host === (process.at || process.machine))) { return { app: app.app, agent: agent.agent }; } }
  }
  return null;
}

async function leave(agentId, label) {
  if (!window.confirm("Disconnect " + label + "? Its watches are removed and it stops reporting. The program itself keeps running, and you can connect it again.")) { return; }
  try {
    await send("/discover", "POST", { disconnect: agentId });
    $("status").textContent = label + " is disconnected.";
    await new Promise((wait) => setTimeout(wait, 2500));   // the instance hears about it on its next call
    found = null;
    await refresh();
    paint(true);
    if (!$("drawer").classList.contains("hidden")) { renderInstances(); }
  } catch (failure) { $("status").textContent = "Could not disconnect: " + failure.message; }
}

function began(iso) {
  const date = new Date(iso);
  return isNaN(date) ? "" : ", started " + date.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", hour12: false });
}

function copyBox(text) {
  const box = el("div", "copybox");
  const code = el("pre", "mono", text);
  const copy = button("small", "Copy", () => {
    navigator.clipboard.writeText(text).then(() => { copy.textContent = "Copied"; setTimeout(() => { copy.textContent = "Copy"; }, 1500); }, () => { copy.textContent = "Select and copy"; });
  });
  box.append(code, copy);
  return box;
}

function connectView() {
  const page = el("div", "home joining");
  const hero = el("div", "hero");
  const heading = el("h1");
  heading.append(apps.length === 0 ? "Connect your first " : "Connect an ", el("span", null, "application"));
  hero.append(heading, el("p", null, "Pick a program that is already running, or start one with a line from below. Nothing is installed into your project and nothing changes in the program until you set a watch."));
  page.appendChild(hero);
  if (found === null) { loadFound().then(() => paint(true)); page.appendChild(el("div", "empty", "Looking for running programs…")); return page; }
  if (found.refused) { page.appendChild(el("div", "panelbox", "Connecting applications needs an account that may change every application: " + found.refused)); return page; }

  const key = found.key || "<the agent key>";
  const address = location.origin;
  // One box per machine: the server's own, then every machine where the Lupa agent runs.
  const machines = [];
  if (found.enabled || (found.hosts || []).length === 0) { machines.push({ title: "Running on this machine" + (found.host ? " (" + found.host + ")" : ""), name: found.host, ok: found.enabled && found.available, why: found.why, processes: found.processes || [] }); }
  for (const host of found.hosts || []) {
    machines.push({ title: "Running on " + host.host, id: host.id, name: host.host, ok: host.available, why: host.why, user: host.user, processes: host.processes || [] });
  }
  for (const machine of machines) {
    const here = el("section", "panelbox");
    here.appendChild(ptitle(machine.title));
    const all = machine.processes.map((process) => Object.assign({}, process, { host: machine.id || "", machine: machine.name || "" }));
    const java = all.filter((process) => process.language === "java" || process.joinable || (process.language === "python" && !process.worker && (process.connected || instanceOf(process))));
    const python = all.filter((process) => process.language === "python" && !java.includes(process) && !process.worker);
    if (!machine.ok) { here.appendChild(el("div", "empty", machine.why)); }
    else if (java.length === 0) { here.appendChild(el("div", "empty", "No program that can be connected is running here" + (machine.user ? " as user " + machine.user : " under the same user as the server") + ". Start yours and it appears in this list within a few seconds.")); }
    for (const process of java) {
      const id = idOf(process);
      const row = el("div", "found");
      const what = el("div", "what");
      what.append(el("b", null, process.name), el("small", "mono muted", (process.language === "python" ? "Python " + (process.version || "") + " · " + (process.detail || "") : (process.detail || "Java")) + (process.at ? " · in container " + process.at : "") + " · process " + process.pid + began(process.started)));
      row.appendChild(what);
      const joined = instanceOf(process);
      if (process.connected || joined) {
        row.appendChild(el("span", "badge", joined ? "connected as " + joined.app : "connected"));
        if (joined) { row.appendChild(button("small", "Disconnect", () => leave(joined.agent, process.name))); }
      }
      else if (joining && joining.id === id && !joining.failed) { row.appendChild(el("span", "muted", joining.note)); }
      else {
        const name = el("input");
        name.type = "text"; name.value = NAMES[id] !== undefined ? NAMES[id] : process.app; name.spellcheck = false;
        name.setAttribute("aria-label", "Name for " + process.name + " in Lupa");
        name.addEventListener("input", () => { NAMES[id] = name.value; });
        name.addEventListener("keydown", (event) => { if (event.key === "Enter") { join(process); } });
        const label = el("label", "as");
        label.append("as", name);
        row.append(label, button("primary", "Connect", () => join(process)));
      }
      here.appendChild(row);
      if (joining && joining.id === id && joining.failed) { here.appendChild(el("div", "problem", joining.note)); }
    }
    for (const process of python) {
      const row = el("div", "found");
      const what = el("div", "what");
      what.append(el("b", null, process.name), el("small", "mono muted", "Python" + (process.version ? " " + process.version : "") + (process.at ? " · in container " + process.at : "") + " · process " + process.pid + began(process.started)));
      row.append(what, el("span", "muted", "A running program can be joined from Python 3.14. Start this one once through lupa run, see below."));
      here.appendChild(row);
    }
    page.appendChild(here);
  }

  const agentBox = el("section", "panelbox");
  agentBox.appendChild(ptitle((found.hosts || []).length === 0 ? "See the programs on another machine" : "Add another machine"));
  agentBox.appendChild(el("p", "fine", "Run the Lupa agent once on the machine where your programs run, as the same user. It finds them and they appear here; you pick one and press Connect. Nothing is restarted and no start command changes. It needs a JDK."));
  agentBox.appendChild(copyBox("./lupa-agent/lupa agent --server " + address + " --key " + key));
  page.appendChild(agentBox);

  const py = "Needs Python 3.12 or newer. ";
  const ways = [
    ["Java and Kotlin", [
      ["jar", "Jar: Spring Boot, Quarkus, Micronaut, Ktor, Kotlin", "Build the jar as you always do and put lupa run in front of the command you already use. Nothing else changes.", "java -jar target/my-app.jar"],
      ["maven", "Maven", "Works, but Maven's own JVM may show up in the list as well. For a clean list build the jar and use the jar option.", "mvn spring-boot:run"],
      ["gradle", "Gradle", "Works, but Gradle's own JVM may show up as well. For a clean list build the jar and use the jar option.", "./gradlew bootRun"],
      ["tomcat", "Tomcat", "Start Tomcat in the foreground through lupa run. Every web application inside it is covered.", "./bin/catalina.sh run"],
      ["starter", "Spring Boot starter, in the build", "If you would rather have it in the project: add the starter and two lines to application.properties. No start command changes, and it does not matter where the program runs.", null],
    ]],
    ["Python", [
      ["script", "Script", py + "Put lupa run in front of the command you already use.", "python app.py"],
      ["django", "Django", py + "The development server. In production use the gunicorn option.", "python manage.py runserver"],
      ["flask", "Flask", py + "The development server. In production use the gunicorn option.", "flask run"],
      ["fastapi", "FastAPI, Starlette, any ASGI server", py, "uvicorn main:app --workers 4"],
      ["gunicorn", "gunicorn: Django, Flask in production", py, "gunicorn app:app --workers 4"],
      ["celery", "Celery", py + "Start each worker through lupa run.", "celery -A tasks worker"],
    ]],
    ["Something else", [
      ["other", "Any command or script", "Whatever starts your program, even a shell script that starts several. Lupa joins every Java and Python program it starts.", "./start.sh"],
      ["env", "Settings in variables", "Set these once, for example in a service file, and the command gets shorter.", null],
    ]],
  ];
  const places = [["machine", "This machine or a server"], ["docker", "Docker (Dockerfile)"], ["compose", "Docker Compose"], ["k8s", "Kubernetes"]];
  const flat = ways.flatMap(([, items]) => items);
  const current = flat.find((w) => w[0] === way) || flat[0];
  const group = ways.find(([, items]) => items.includes(current)) || ways[0];
  const fixed = current[0] === "starter" || current[0] === "env";
  const tail = current[3];
  const asList = (text) => text.replace("target/my-app.jar", "/app/my-app.jar").split(" ").join("\", \"");
  const there = "Inside a container this machine is not 127.0.0.1: use the server's address as the container sees it. ";
  let note = current[2], text;
  if (current[0] === "starter") {
    text = "<dependency>\n  <groupId>io.github.uselupa</groupId>\n  <artifactId>lupa-spring-boot-starter</artifactId>\n  <version>0.40.0</version>\n</dependency>\n\nlupa.server=" + address + "\nlupa.key=" + key;
  } else if (current[0] === "env") {
    text = "LUPA_SERVER=" + address + "\nLUPA_APP=my-app\nLUPA_AGENT_KEY=" + key + "\n\n./lupa-agent/lupa run -- java -jar my-app.jar";
  } else if (place === "docker") {
    note += " Copy the lupa-agent folder into the image and start the program through it. " + there;
    text = "COPY lupa-agent /lupa\nENV LUPA_SERVER=" + address + " LUPA_APP=my-app LUPA_AGENT_KEY=" + key + "\nENTRYPOINT [\"/lupa/lupa\", \"run\", \"--\", \"" + asList(tail) + "\"]";
  } else if (place === "compose") {
    note += " Mount the folder instead of changing the image. " + there;
    text = "services:\n  my-app:\n    volumes:\n      - ./lupa-agent:/lupa:ro\n    environment:\n      LUPA_SERVER: " + address + "\n      LUPA_APP: my-app\n      LUPA_AGENT_KEY: " + key + "\n    command: [\"/lupa/lupa\", \"run\", \"--\", \"" + asList(tail) + "\"]";
  } else if (place === "k8s") {
    note += " Put the lupa-agent folder in the image as for Docker, then set these on the container. Use the server's service address, not 127.0.0.1.";
    text = "env:\n  - { name: LUPA_SERVER, value: \"" + address + "\" }\n  - { name: LUPA_APP, value: my-app }\n  - { name: LUPA_AGENT_KEY, value: \"" + key + "\" }\ncommand: [\"/lupa/lupa\", \"run\", \"--\", \"" + asList(tail) + "\"]";
  } else {
    note += " Unpack lupa-agent.zip next to the program.";
    text = "./lupa-agent/lupa run --server " + address + " --app my-app --key " + key + " -- " + tail;
  }
  const other = el("section", "panelbox");
  other.appendChild(ptitle("Or start a program connected"));
  const pick = (options, value, change) => {
    const select = el("select", "waypick");
    for (const [id, label] of options) { const o = el("option", null, label); o.value = id; if (id === value) { o.selected = true; } select.appendChild(o); }
    select.addEventListener("change", () => change(select.value));
    return select;
  };
  const field = (label, select) => { const f = el("label", "waygroup", label); f.appendChild(select); return f; };
  const row = el("div", "wayrow");
  row.appendChild(field("Language", pick(ways.map(([name], i) => [String(i), name]), String(ways.indexOf(group)), (i) => { way = ways[Number(i)][1][0][0]; paint(true); })));
  row.appendChild(field("Framework or tool", pick(group[1].map(([id, label]) => [id, label]), current[0], (id) => { way = id; paint(true); })));
  if (!fixed) { row.appendChild(field("Where it runs", pick(places, place, (id) => { place = id; paint(true); }))); }
  other.appendChild(row);
  other.append(el("p", "fine", note), copyBox(text));
  page.appendChild(other);
  if (apps.length > 0) { page.appendChild(button("small", "Back", () => go({ name: "home" }))); }
  return page;
}

function homeView() {
  const page = el("div", "home");
  const hero = el("div", "hero");
  const heading = el("h1");
  heading.append("Which class do you ", el("span", null, "suspect?"));
  const find = el("div", "finder big");
  const input = el("input");
  input.type = "text"; input.id = "home-find"; input.autocomplete = "off"; input.spellcheck = false;
  input.placeholder = "Search a class or a method, for example OrderService";
  input.setAttribute("aria-label", "Search a class or a method");
  const palette = el("div", "palette hidden");
  find.append(icon("M13.2 13.2 17 17M9 3.5a5.5 5.5 0 1 0 0 11a5.5 5.5 0 0 0 0-11z"), input, el("kbd", null, "/"), palette);
  finder(input, palette);
  hero.append(heading, find, el("p", null, "Open its source, then select the lines to watch. No new build and no restart."));
  page.appendChild(hero);
  if (guideWanted()) { page.appendChild(guide(1)); }
  page.appendChild(homeLists());
  return page;
}

function homeLists() {
  const cols = el("div", "cols");
  cols.id = "home-lists";
  const classes = el("div");
  classes.appendChild(ptitle("Recently watched"));
  const names = recent();
  if (names.length === 0) { classes.appendChild(el("div", "empty", "Nothing yet. Search for a class above to open it.")); }
  for (const name of names) {
    const on = appProbes().filter((probe) => probe["class"] === name);
    const yours = on.filter(mine);
    const link = button("clink", null, () => go({ name: "class", className: name, watchId: null }));
    const grow = el("span", "grow");
    grow.append(el("b", null, shortClass(name)), el("span", "mono", name),
      el("small", null, on.length === 0 ? "no watches" : plural(on.length, "watch").replace("watchs", "watches") + (yours.length ? ", " + yours.length + " yours" : "")));
    link.append(grow, icon("M7.5 4.5 13 10l-5.5 5.500"));
    classes.appendChild(link);
  }
  const watches = el("div", "wide");
  const yours = appProbes().filter(mine).reverse();
  const live = yours.filter((probe) => !state(probe).done);
  watches.appendChild(ptitle("Your watches", yours.length ? live.length + " running, " + (yours.length - live.length) + " finished" : ""));
  if (yours.length === 0) { watches.appendChild(el("div", "empty", "You are not watching anything. Open a class and select the lines you want to see.")); }
  for (const probe of live.concat(yours.filter((p) => state(p).done)).slice(0, 8)) {
    const where = state(probe);
    const card = el("div", "wcard" + (where.done ? " done" : ""));
    const grow = el("div", "grow");
    const foot = el("div", "foot");
    foot.appendChild(el("span", null, where.word + ", " + counted(probe) + (where.done ? "" : ", " + left(probe))));
    if (!where.done) {
      const halt = button("small", "Stop", (event) => { event.stopPropagation(); stop(probe); });
      halt.disabled = !me.write;
      foot.appendChild(halt);
    }
    grow.append(el("b", null, title(probe)), el("div", "mono", where.say || where.done ? where.text : probe["class"]), foot);
    card.append(el("span", "dot " + (where.done ? "off" : kind(probe))), grow);
    if (!where.done) { card.addEventListener("click", () => go({ name: "class", className: probe["class"], watchId: probe.id })); }
    watches.appendChild(card);
  }
  const total = appProbes();
  const capturing = total.filter((probe) => state(probe).key === "capturing").length;
  const people = new Set(total.map((probe) => probe.createdBy)).size;
  const more = button("more", "All watches in " + (currentApp() || "this application") + ": " + plural(total.length, "watch").replace("watchs", "watches") + " from " + plural(people, "person").replace("persons", "people") + ", " + capturing + " capturing now",
    () => go({ name: "all" }));
  watches.appendChild(more);
  watches.appendChild(button("more", "Requests this application has served in the last days", () => go({ name: "requests" })));
  cols.append(classes, watches);
  return cols;
}

function ptitle(text, right) {
  const node = el("div", "ptitle");
  node.appendChild(el("span", null, text));
  if (right !== undefined && right !== "") { node.appendChild(el("small", null, right)); }
  return node;
}

// ---- class view ----

// The two side panels can be folded away so the code has the room. The choice is remembered in this browser.
const fold = { rail: remembered("lupa.fold.rail", true), runs: remembered("lupa.fold.runs", false) };
function remembered(key, fallback) { try { const stored = localStorage.getItem(key); return stored === null ? fallback : stored === "1"; } catch (ignored) { return fallback; } }
function folded(which, value) { fold[which] = value; try { localStorage.setItem("lupa.fold." + which, value ? "1" : "0"); } catch (ignored) { /* kept for this visit only */ } paint(true); }

function slim(which, label, count) {
  const side = el("aside", "panel slim " + which);
  const open = button("slimbtn", null, () => folded(which, false));
  open.title = label;
  open.setAttribute("aria-label", "Show " + label.toLowerCase());
  open.append(el("span", "slimarrow", which === "rail" ? "\u00bb" : "\u00ab"), el("span", "slimtext", label));
  if (count) { open.appendChild(el("b", "slimcount", count)); }
  side.appendChild(open);
  return side;
}

function foldButton(which, label) {
  const hide = button("small foldbtn", which === "rail" ? "\u00ab" : "\u00bb", () => folded(which, true));
  hide.title = "Hide " + label.toLowerCase();
  hide.setAttribute("aria-label", "Hide " + label.toLowerCase());
  return hide;
}

function classView() {
  const page = el("div", "cls");
  page.append(fold.rail ? slim("rail", "Classes and watches", "") : classRail(), classMid());
  const probe = watchOpen();
  if (probe) { page.appendChild(fold.runs ? slim("runs", "Captures", String(runs.length)) : runsPanel(probe)); }
  return page;
}

function classRail() {
  const rail = el("aside", "panel rail");
  const railTitle = ptitle("Recent classes");
  railTitle.appendChild(foldButton("rail", "Classes and watches"));
  rail.appendChild(railTitle);
  const list = el("div", "stack");
  for (const name of recent()) {
    const on = appProbes().filter((probe) => probe["class"] === name);
    const item = button("cl", null, () => go({ name: "class", className: name, watchId: null }));
    item.setAttribute("aria-current", String(name === cls.name));
    item.append(el("b", null, shortClass(name)), el("span", "mono", name), el("small", null, on.length + (on.length === 1 ? " watch" : " watches") + ", " + on.filter(mine).length + " yours"));
    list.appendChild(item);
  }
  rail.appendChild(list);
  const here = appProbes().filter((probe) => probe["class"] === cls.name).reverse();
  const yours = here.filter(mine);
  rail.appendChild(ptitle("Watches here", String(here.length)));
  const seg = el("div", "seg");
  for (const [key, label] of [["mine", "Mine " + yours.length], ["everyone", "Everyone " + here.length]]) {
    const option = button(null, label, () => { whose = key; paint(); });
    option.setAttribute("aria-pressed", String(whose === key));
    seg.appendChild(option);
  }
  rail.appendChild(seg);
  const rows = el("div", "stack");
  const shown = whose === "mine" ? yours : here;
  if (shown.length === 0) { rows.appendChild(el("div", "empty", "No watches on this class" + (whose === "mine" ? " of yours" : "") + ". Select lines in the code to start one.")); }
  for (const probe of shown.slice(0, 12)) {
    const where = state(probe);
    const row = el("div", "wrow");
    row.setAttribute("aria-current", String(view.watchId === probe.id));
    row.tabIndex = 0;
    const open = () => go({ name: "class", className: cls.name, watchId: view.watchId === probe.id ? null : probe.id });
    row.addEventListener("click", open);
    row.addEventListener("keydown", (event) => { if (event.key === "Enter") { open(); } });
    const grow = el("span", "grow");
    grow.append(el("b", null, title(probe, true)), el("small", null, counted(probe) + (mine(probe) ? "" : ", by " + probe.createdBy)));
    if (where.say || where.done) { grow.appendChild(el("span", where.key === "problem" || where.key === "waiting" ? "said" : "muted", where.text)); }
    const foot = el("span", "foot");
    const halt = button("small", where.done ? "Remove" : "Stop", (event) => { event.stopPropagation(); stop(probe); });
    halt.disabled = !me.write;
    foot.append(el("span", null, where.done ? where.word : left(probe)), halt);
    grow.appendChild(foot);
    row.append(el("span", "dot " + (where.done ? "off" : kind(probe))), grow);
    rows.appendChild(row);
  }
  if (shown.length > 12 || (whose === "mine" && here.length > yours.length)) {
    const others = whose === "mine" ? here.length - yours.length : shown.length - 12;
    rows.appendChild(button("more", others + " more" + (whose === "mine" ? " from other people" : ""), () => { all.cls = cls.name; all.whose = "everyone"; go({ name: "all" }); }));
  }
  rail.appendChild(rows);
  return rail;
}

// Does the file on screen look like the class that is running? Each method the application reports
// should have its name on, or just above, the line where its code starts.
function matches() {
  if (!cls.source || !cls.source.found || !cls.outline || !cls.outline.methods) { return null; }
  let checked = 0, wrong = 0;
  for (const method of cls.outline.methods) {
    // Constructors and compiler-made methods often have no text of their own in the file.
    if (method.name.startsWith("new ") || method.name.includes("$") || method.name.startsWith("<")) { continue; }
    const name = method.name.split(".").pop();   // a Python method arrives as Class.method
    checked++;
    let found = false;
    for (let line = method.line; line >= Math.max(1, method.line - 8) && !found; line--) { found = (cls.source.lines[line - 1] || "").includes(name + "("); }
    if (!found) { wrong++; }
  }
  return checked === 0 ? null : wrong === 0;
}

function classMid() {
  const mid = el("section", "panel mid");
  const head = el("div", "filehead");
  const sourced = cls.source && cls.source.found;
  head.appendChild(el("span", "fname", sourced ? cls.source.file.split("/").pop() : shortClass(cls.name)));
  const same = matches();
  const check = "M2.5 7.5 5.5 10.5 11.5 3.5";
  if (sourced && same === true) {
    const badge = el("span", "badge");
    badge.append(icon(check, "0 0 14 14"), el("span", null, commitNote(true)));
    head.appendChild(badge);
  } else if (sourced && same === false) {
    const badge = el("span", "badge warn");
    badge.append(icon("M7 3.500v4.500M7 10.500v.010", "0 0 14 14"), el("span", null, commitNote(false)));
    head.appendChild(badge);
  } else if (cls.source && !sourced) {
    head.appendChild(el("span", "badge plain", cls.source.connected ? "this class's source file was not found" : "source is not connected"));
  }
  head.appendChild(el("span", "spacer"));
  const already = appProbes().some((probe) => probe["class"] === cls.name && probe.kind === "exception" && !state(probe).done);
  const errors = button(null, already ? "Errors are being caught" : "Catch errors in this class", () => start({ kind: "exception" }, cls.name));
  errors.disabled = already || !me.write;
  head.appendChild(errors);
  mid.appendChild(head);

  const probe = watchOpen();
  const run = probe ? currentRun() : null;
  if (!probe && guideWanted()) { mid.appendChild(guide(2)); }
  if (probe && run) { mid.appendChild(stepper(probe, run)); }
  else if (probe) {
    // Started, nothing captured yet: say what to do next instead of leaving an empty screen.
    const where = state(probe);
    const wait = el("div", "waiting");
    wait.append(el("b", null, where.key === "ready" ? "Watching. Now make this code run." : where.word + "."),
      el("span", null, where.key === "ready" ? "Use your application the way that reaches " + title(probe, true).toLowerCase() + ": call the endpoint, press the button, run the job. The values appear here by themselves, usually within a few seconds. It stops watching by itself in " + (left(probe).replace(" left", "") || "a moment") + "." : where.text));
    mid.appendChild(wait);
  }
  mid.appendChild(codeBox(probe, run));
  if (cls.source && !sourced) {
    const note = el("div", "connect");
    note.append(el("b", null, cls.source.connected ? "This class's source file was not found." : "Connect the source to see the code here."),
      el("span", null, cls.source.connected
        ? "It was looked for under the folders given with --sources. Below are the methods the running application reports; click one to watch it."
        : "Start the server with one more option, pointing at a checkout of this application. Until then, below are the methods the running application reports; click one to watch it, or type a class and a line in the box at the top, for example " + shortClass(cls.name) + ":120."));
    if (!cls.source.connected) { note.appendChild(el("code", null, "java -jar lupa-server.jar … --sources /path/to/" + (currentApp() || "your-app"))); }
    mid.insertBefore(note, mid.lastChild);
  }
  const legend = el("div", "legend");
  if (run && run.kind === "blk") {
    const ran = el("span"); ran.append(el("i", "dot blk"), "ran in this run");
    const changed = el("span"); const sample = el("span", "chip"); sample.append(el("i", null, "name = "), "value"); changed.append(sample, "set on that line");
    legend.append(ran, changed, el("span", null, plural(run.path.length, "line") + " ran in this run."));
  } else {
    legend.appendChild(el("span", null, "Click a line to watch it, or drag over several lines for a block."));
  }
  mid.appendChild(legend);
  return mid;
}

function stepper(probe, run) {
  const bar = el("div", "stepper");
  const index = runs.indexOf(run);
  const move = (target) => { if (target) { runId = target.id; paint(); } };
  const previous = button("small", "Previous", () => move(runs[index - 1]));
  previous.disabled = index <= 0;
  const next = button("small", "Next", () => move(runs[index + 1]));
  next.disabled = index >= runs.length - 1;
  const word = run.kind === "blk" ? "Run " : run.kind === "err" ? "Error " : "Capture ";
  bar.append(previous, el("b", null, word + (index + 1).toLocaleString() + " of " + runs.length.toLocaleString()), next);
  if (run.kind === "blk") {
    const same = runs.slice(index + 1).find((other) => other.key === run.key) || runs.find((other) => other.key === run.key && other !== run);
    const onPath = button("small", "Next on this path", () => move(same));
    onPath.disabled = !same;
    bar.appendChild(onPath);
  }
  bar.appendChild(el("span", "meta", clock(run.time) + "  " + run.host + (run.kind === "err" ? "  " + run.what : "")));
  return bar;
}

const KEYWORDS = new Set("abstract boolean break byte case catch char class const continue default do double else enum extends final finally float for if implements import instanceof int interface long native new null package private protected public record return short static super switch synchronized this throw throws transient try var void volatile while true false".split(" "));

const PY_KEYWORDS = new Set("False None True and as assert async await break class continue def del elif else except finally for from global if import in is lambda nonlocal not or pass raise return try while with yield match case self".split(" "));

function highlight(text) {
  const node = el("span", "src");
  // The file's ending says which language it is: Python has # comments, both kinds of quotes, and // is a division.
  const python = !!(cls && cls.source && cls.source.file && cls.source.file.endsWith(".py"));
  const pattern = python
    ? /(#.*$)|("(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*')|\b(\d+(?:\.\d+)?)\b|\b([A-Za-z_]\w*)\b/g
    : /(\/\/.*$|\/\*.*?\*\/|^\s*\*.*$)|("(?:[^"\\]|\\.)*")|\b(\d+(?:\.\d+)?[dDfFlL]?)\b|\b([A-Za-z_]\w*)\b/g;
  const words = python ? PY_KEYWORDS : KEYWORDS;
  let at = 0, match;
  while ((match = pattern.exec(text)) !== null) {
    node.append(text.slice(at, match.index));
    at = match.index + match[0].length;
    const style = match[1] ? "com" : match[2] ? "str" : match[3] ? "lit" : words.has(match[4]) ? "kw" : null;
    node.append(style ? el("i", style, match[0]) : match[0]);
  }
  node.append(text.slice(at));
  return node;
}

// The lines to show: the real file when the server has it, else a skeleton built from what the
// running application reports (where each method's code starts and ends).
function codeLines() {
  if (cls.source && cls.source.found) { return cls.source.lines.map((text, index) => ({ n: index + 1, text: text })); }
  // Without the file: one row per method, plus any line that a watch, a run or the selection is on.
  const methods = cls.outline && cls.outline.methods ? cls.outline.methods : [];
  if (methods.length === 0) { return []; }
  const wanted = new Map();
  for (const method of methods) {
    wanted.set(method.line, { n: method.line, text: (method.name.startsWith("new ") ? "" : "    ") + method.name + "(" + method.params.join(", ") + ")", skeleton: true, range: method.end > method.line ? "to line " + method.end : "" });
  }
  const add = (n) => { if (n > 0 && !wanted.has(n)) { wanted.set(n, { n: n, text: "", skeleton: true }); } };
  for (const probe of appProbes().filter((candidate) => candidate["class"] === cls.name && candidate.kind !== "exception")) { add(probe.line); if (probe.endLine > probe.line) { add(probe.endLine); } }
  const run = currentRun();
  if (run) { for (const frame of run.frames) { if (frame.where.split(":")[0].split(".")[0] === shortClass(cls.name).split("$")[0]) { add(frame.line); } } }
  if (sel) { add(sel.from); add(sel.to); }
  return [...wanted.values()].sort((x, y) => x.n - y.n);
}

// "Type{a=1, b=\"x\", c=Other{d=2}}" -> { type, fields: [[name, value]], more } so an object reads as a list, not as one long line.
function splitTop(text) {
  const parts = [];
  let depth = 0, quote = false, start = 0;
  for (let i = 0; i < text.length; i++) {
    const c = text[i];
    if (quote) { if (c === "\\") { i++; } else if (c === '"') { quote = false; } continue; }
    if (c === '"') { quote = true; }
    else if (c === "{" || c === "[" || c === "(") { depth++; }
    else if (c === "}" || c === "]" || c === ")") { depth--; }
    else if (c === "," && depth === 0 && text[i + 1] === " ") { parts.push(text.slice(start, i)); start = i + 2; }
  }
  parts.push(text.slice(start));
  return parts;
}

function asObject(value) {
  // The closing brace may be missing: a long value is cut after a fixed length and ends in "...".
  const match = /^([\w$.]+)\{([\s\S]*?)\}?$/.exec(String(value).trim());
  if (!match) { return null; }
  const fields = [];
  let more = false;
  const parts = splitTop(match[2]);
  if (!/\}$/.test(String(value).trim())) { parts.pop(); more = true; }   // the last piece was cut in the middle
  for (const part of parts) {
    if (/^(\.\.\.|…)/.test(part.trim())) { more = String(part.trim()).replace(/^(\.\.\.|…)\s*/, "") || true; continue; }
    const cut = part.indexOf("=");
    if (cut > 0 && /^[\w$.]+$/.test(part.slice(0, cut))) { fields.push([part.slice(0, cut), part.slice(cut + 1)]); }
    else { return null; }
  }
  return fields.length ? { type: match[1], fields: fields, more: more } : null;
}

function valueNode(value, depth) {
  const text = String(value);
  const object = depth < 3 ? asObject(text) : null;
  if (!object) { return el("span", "vv" + (text === "***" ? " masked" : text === "null" ? " nul" : ""), text); }
  const box = el("div", "vobj");
  box.appendChild(el("span", "vtype", object.type));
  const grid = el("div", "vgrid");
  for (const [name, inner] of object.fields) { grid.append(el("span", "vk", name), valueNode(inner, depth + 1)); }
  if (object.more) { grid.append(el("span", "vk", "…"), el("span", "vv nul", typeof object.more === "string" ? object.more.replace(/^\+/, "") + " not shown" : "more fields not shown")); }
  box.appendChild(grid);
  return box;
}

// Captured variables, one per row: the name on the left, the value on the right.
function varTable(vals, tone) {
  const grid = el("div", "vgrid top" + (tone ? " " + tone : ""));
  for (const [name, value] of vals) { if (name !== "this") { grid.append(el("span", "vk", name), valueNode(value, 0)); } }
  return grid;
}

// A list, set, map or array as the agent writes it: "ArrayList(size=3)[a, b]", "HashMap(size=2){k=v}", "int[4]{1, 2}".
function asContainer(value) {
  const text = String(value).trim();
  let match = /^([\w$.]+)\(size=(\d+)\)([\[{])([\s\S]*)$/.exec(text);
  let type, size, map, body;
  if (match) { type = match[1]; size = Number(match[2]); map = match[3] === "{"; body = match[4]; }
  else {
    match = /^([\w$.]+)\[(\d+)\]\{([\s\S]*)$/.exec(text);
    if (!match) { return null; }
    type = match[1] + "[]"; size = Number(match[2]); map = false; body = match[3];
  }
  const closed = body.endsWith(map ? "}" : "]") || (!/\(size=/.test(text) && body.endsWith("}"));
  if (closed) { body = body.slice(0, -1); }
  const items = [];
  let more = closed ? false : true;
  const parts = splitTop(body);
  if (!closed) { parts.pop(); }
  for (const part of parts) {
    if (/^(\.\.\.|…)/.test(part.trim())) { more = part.trim().replace(/^(\.\.\.|…)\s*/, "") || true; continue; }
    if (map) {
      const cut = part.indexOf("=");
      items.push(cut > 0 ? [part.slice(0, cut), part.slice(cut + 1)] : [String(items.length), part]);
    } else { items.push(["[" + items.length + "]", part]); }
  }
  return { type: type, size: size, map: map, items: items, more: more };
}

const opened = new Set();   // tree nodes the person opened; kept across redraws
const seenKeys = new Set();
function shortType(type) { return String(type).split(".").pop(); }

// One variable, or one field of an object, as a row; objects and collections open into their parts.
// Adds a variable's name to the list of hidden names; new captures show it as ***.
function hideButton(name) {
  if (!adminHere() || name === "this" || /^\d+$/.test(name)) { return null; }
  const hide = button("thide", "Hide", async () => {
    if (!window.confirm("Hide every variable or field called \"" + name + "\" for all applications? Its values show as *** in new captures. Earlier captures keep what they held. You can take the name off again in Settings.")) { return; }
    try {
      const rules = await api("/settings/masking");
      const names = Array.from(new Set(rules.names.concat(name)));
      const body = Array.from(new Set(rules.bodyNames.concat(name)));
      await send("/settings/masking", "POST", { names: names, bodyNames: body, showOnly: rules.showOnly, shapes: rules.shapes });
      prefs.rules = null; prefs.draft = null;
      $("status").textContent = "\"" + name + "\" is hidden from now on.";
    } catch (failure) { $("status").textContent = failure.message; }
  });
  hide.title = "Hide this name from now on";
  hide.setAttribute("aria-label", "Hide " + name);
  return hide;
}

function treeNode(path, name, value, depth) {
  const text = String(value);
  const object = asObject(text);
  const box = object ? null : asContainer(text);
  const kids = object ? object.fields : box ? box.items : null;
  const hay = (name + " " + text).toLowerCase();
  if (!kids) {
    const row = el("div", "trow");
    row.dataset.hay = hay;
    row.append(el("span", "vk", name), el("span", "vv" + (text === "***" ? " masked" : text === "null" ? " nul" : ""), text));
    const hide = text === "***" ? null : hideButton(name);
    if (hide) { row.appendChild(hide); }
    return row;
  }
  const node = el("div", "tn");
  node.dataset.hay = hay;
  const key = path;
  const head = button("thead", null, () => {
    if (opened.has(key)) { opened.delete(key); } else { opened.add(key); }
    node.classList.toggle("open", opened.has(key));
  });
  const count = object ? kids.length + (object.more ? "+" : "") + " fields" : (box.map ? box.size + " entries" : box.size + " items");
  head.append(el("span", "caret", "▸"), el("span", "vk", name), el("span", "ttype", shortType(object ? object.type : box.type)), el("small", "tcount", count));
  const body = el("div", "tbody");
  for (const [childName, childValue] of kids) { body.appendChild(treeNode(path + "/" + childName, childName, childValue, depth + 1)); }
  const more = object ? object.more : box.more;
  if (more) { body.appendChild(el("div", "tmore", typeof more === "string" ? more.replace(/^\+/, "") + " not shown" : "more not shown")); }
  if (kids.length === 0 && !more) { body.appendChild(el("div", "tmore", "empty")); }
  const hideNode = hideButton(name);
  node.append(head, body);
  if (hideNode) { hideNode.classList.add("onhead"); node.appendChild(hideNode); }
  node.dataset.key = key;
  // A variable seen for the first time opens by itself if it is small; after that the person decides.
  if (!seenKeys.has(key)) { seenKeys.add(key); if (depth === 0 && kids.length <= 12) { opened.add(key); } }
  node.classList.toggle("open", opened.has(key));
  return node;
}

// Shows what matches the words typed and opens the way to it; no redraw, so typing is never interrupted.
function filterTree(root, query) {
  const words = query.trim().toLowerCase().split(/\s+/).filter(Boolean);
  const visit = (node) => {
    const children = [...node.children].filter((child) => child.classList.contains("tn") || child.classList.contains("trow") || child.classList.contains("tbody"));
    let any = false;
    for (const child of children) {
      if (child.classList.contains("tbody")) { any = visit(child) || any; continue; }
      let own = words.every((word) => (child.dataset.hay || "").includes(word));
      if (child.classList.contains("tn")) { own = visit(child) || own; if (own && words.length) { child.classList.add("open"); } else if (!words.length) { child.classList.toggle("open", opened.has(child.dataset.key || "")); } }
      child.hidden = words.length > 0 && !own;
      any = any || own;
    }
    return any;
  };
  visit(root);
}

// The inspector: everything the selected capture holds, in a tree, beside the code.
function inspector(probe) {
  const panel = el("aside", "panel runs inspector");
  const head = ptitle("Variables", runs.length.toLocaleString());
  head.appendChild(foldButton("runs", "Variables"));
  panel.appendChild(head);
  if (runs.length === 0) { panel.appendChild(el("div", "empty", state(probe).text)); return panel; }
  const current = currentRun();
  // Newest first. One line whatever the count: step with the buttons, or pick a time from the list.
  const newest = [...runs].reverse();
  const at = Math.max(0, newest.indexOf(current));
  const strip = el("div", "capstep");
  const go = (to) => { const target = newest[to]; if (target) { runId = target.id; paint(); } };
  const newer = button("small", "\u2190 Newer", () => go(at - 1)); newer.disabled = at <= 0;
  const older = button("small", "Older \u2192", () => go(at + 1)); older.disabled = at >= newest.length - 1;
  const pick = el("select", "tpick");
  pick.setAttribute("aria-label", "Pick a capture");
  newest.slice(0, 200).forEach((run, index) => {
    const option = el("option", null, clock(run.time) + "  (" + (runs.length - index).toLocaleString() + ")");
    option.value = run.id; option.selected = run === current;
    pick.appendChild(option);
  });
  if (at >= 200) { const option = el("option", null, clock(current.time) + "  (" + (runs.length - at).toLocaleString() + ")"); option.value = current.id; option.selected = true; pick.appendChild(option); }
  pick.addEventListener("change", () => { const chosen = newest[pick.selectedIndex]; if (chosen) { runId = chosen.id; paint(); } });
  strip.append(newer, pick, older);
  panel.appendChild(strip);
  if (!current) { panel.appendChild(el("div", "empty", "Pick a capture.")); return panel; }
  const tools = el("div", "ttools");
  const search = el("input", "tsearch");
  search.type = "search"; search.placeholder = "Find a variable or a value"; search.setAttribute("aria-label", "Find a variable or a value");
  const holder = el("div", "tree");
  search.addEventListener("input", () => filterTree(holder, search.value));
  const every = (open) => { for (const node of holder.querySelectorAll(".tn")) { node.classList.toggle("open", open); } };
  tools.append(search, button("small", "Open all", () => every(true)), button("small", "Close all", () => every(false)));
  panel.appendChild(tools);
  const vals = [...current.frames[0].vals];
  const ordered = vals.filter(([name]) => name !== "this").concat(vals.filter(([name]) => name === "this"));
  if (ordered.length === 0) { holder.appendChild(el("div", "empty", "No local variables here.")); }
  for (const [name, value] of ordered) { holder.appendChild(treeNode(probe.id + "/" + name, name, value, 0)); }
  panel.appendChild(holder);
  return panel;
}

// An object on a code line is a short summary (type, first fields); the whole of it is in the Variables panel and in the tooltip.
function compactValue(value) {
  const text = String(value);
  const object = asObject(text);
  if (!object) { return text.length > 60 ? text.slice(0, 60) + "…" : text; }
  const shown = object.fields.slice(0, 2).map(([key, inner]) => key + "=" + (String(inner).length > 20 ? String(inner).slice(0, 20) + "…" : inner));
  const rest = object.fields.length - shown.length + (object.more ? 1 : 0);
  return shortType(object.type) + " { " + shown.join(", ") + (rest > 0 ? ", +" + rest + " more" : "") + " }";
}

const openChips = new Set();   // object chips the person opened on the code lines
function chipFor(name, value, extra) {
  const chip = el("span", "chip" + (extra ? " " + extra : ""));
  chip.append(el("i", null, name + " = "), compactValue(value));
  chip.title = name + " = " + value;
  return chip;
}

// A value is set where a statement ends, which can be several lines below where it starts: "User user = repo.find(..)" then
// ".or(..)" then ".orElseThrow(..)". Show it on the first line, where the name is written.
function statementStart(textOf, at, name) {
  const ends = (line) => { const t = line.trim(); return t === "" || /[;{}]\s*(\/\/.*)?$/.test(t) || /^(\/\/|\/\*|\*|@)/.test(t); };
  let start = at;
  for (let step = 0; step < 12; step++) {
    const above = textOf.get(start - 1);
    if (above === undefined || ends(above)) { break; }
    start--;
  }
  const written = new RegExp("(^|[^\\w$.])" + name.replace(/[.*+?^${}()|[\]\\]/g, "\\$&") + "\\s*=[^=]");
  return start < at && written.test(textOf.get(start) || "") ? start : at;
}

// While the mouse is down only the highlight moves: the lines are not drawn again and nothing is
// inserted between them, so the line under the pointer never shifts. The form for the watch appears on release.
function markSelection() {
  for (const row of document.querySelectorAll(".crow[data-n]")) {
    const n = Number(row.dataset.n);
    row.classList.toggle("sel", Boolean(sel) && n >= sel.from && n <= sel.to);
  }
}

function codeBox(probe, run) {
  const box = el("div", "codebox");
  const lines = codeLines();
  if (lines.length === 0) {
    box.appendChild(el("div", "empty", cls.outline && cls.outline.error ? cls.outline.error : "Asking the application for this class…"));
    return box;
  }
  const here = appProbes().filter((candidate) => candidate["class"] === cls.name && candidate.kind !== "exception" && !state(candidate).done);
  const simple = shortClass(cls.name).split("$")[0];
  const errFrames = run && run.kind === "err" ? run.frames.filter((frame) => frame.where.split(".")[0] === simple) : [];
  const pathFirst = run && run.kind === "blk" ? run.path[0] : 0, pathLast = run && run.kind === "blk" ? run.path[run.path.length - 1] : 0;
  const moved = new Map();
  const textOf = new Map(lines.map((line) => [line.n, line.text]));
  if (run && run.kind === "blk") {
    for (const [at, list] of run.changes) {
      for (const change of list) {
        const target = statementStart(textOf, at, change.name);
        if (!moved.has(target)) { moved.set(target, []); }
        moved.get(target).push(change);
      }
    }
  }
  for (const line of lines) {
    const n = line.n;
    const row = el("div", "crow" + (line.skeleton ? " skel" : ""));
    const gut = el("span", "gut");
    const num = el("span", "num", n);
    // The whole line is the handle: press on it to select it, drag over others or shift-click to make a block.
    row.title = "Click to watch this line; drag or shift-click to watch a block";
    row.dataset.n = String(n);
    row.addEventListener("mousedown", (event) => {
      if (event.button !== 0 || event.target.closest("button")) { return; }
      event.preventDefault();
      const when = sel ? sel.when : "";
      sel = event.shiftKey && sel ? { from: Math.min(sel.from, n), to: Math.max(sel.to, n), when: when } : { from: n, to: n, anchor: n };
      dragging = !event.shiftKey;
      paint(true); // a form from an earlier selection is removed here, before the pointer moves on
    });
    row.addEventListener("mouseenter", () => {
      if (dragging && sel) { const anchor = sel.anchor || sel.from; if (sel.from !== Math.min(anchor, n) || sel.to !== Math.max(anchor, n)) { sel = { from: Math.min(anchor, n), to: Math.max(anchor, n), anchor: anchor }; markSelection(); } }
    });
    const chips = el("span", "chips");
    const expanded = [];
    let under = null, underClass = "";

    if (run && run.kind === "blk") {
      const ran = run.path.includes(n);
      if (n >= pathFirst && n <= pathLast) { gut.appendChild(el("span", "path" + (n === pathFirst ? " start" : n === pathLast ? " end" : ""))); }
      if (ran) {
        row.classList.add("ran");
        // An "if" that ran: did the code under it run too? Said on the line, so the way through reads without guessing.
        if (/^\s*(\}\s*else\s+)?if\b.*\{\s*$/.test(line.text)) {
          let next = n + 1;
          while (probe && next <= probe.endLine && /^\s*(\/\/.*)?$/.test(textOf.get(next) || "")) { next++; }
          if (probe && next <= probe.endLine) {
            const went = run.path.includes(next);
            chips.appendChild(el("span", "branch " + (went ? "yes" : "no"), went ? "went in" : "skipped"));
          }
        }
        // A line that hands a lambda to something: say whether the lambda body ran in this run.
        if (LAMBDA_LINE.test(line.text) && !/^\s*(case|default)\b/.test(line.text)) {
          const at = run.frames.findIndex((frame) => frame.line === n);
          const after = run.frames[at + 1];
          const called = at >= 0 && (run.frames[at].lambdaCalled || (after && after.lambda));
          chips.appendChild(el("span", "branch " + (called ? "yes" : "no"), called ? "lambda called" : "lambda not called"));
        }
        const hot = run.focal && run.focal.line === n;
        gut.appendChild(el("span", "pdot" + (hot ? " big" : "")));
        for (const change of moved.get(n) || []) {
          if (hot && change.name === run.focal.name) { continue; }
          const chip = chipFor(change.name, change.value);
          if (asObject(String(change.value)) || asContainer(String(change.value))) {
            const key = n + "/" + change.name;
            chip.classList.add("expandable");
            chip.setAttribute("role", "button");
            chip.tabIndex = 0;
            chip.title = "Click to see every field";
            const toggle = (event) => { event.stopPropagation(); if (openChips.has(key)) { openChips.delete(key); } else { openChips.add(key); } paint(true); };
            chip.addEventListener("mousedown", (event) => event.stopPropagation());
            chip.addEventListener("click", toggle);
            chip.addEventListener("keydown", (event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); toggle(event); } });
            if (openChips.has(key)) { chip.classList.add("openchip"); expanded.push([change.name, change.value]); }
          }
          chips.appendChild(chip);
          if (change.was !== null) { chips.appendChild(el("span", "was", "was " + change.was)); }
        }
        if (hot) {
          row.classList.add("hot");
          const steps = run.focal.steps, lastStep = steps[steps.length - 1], before = steps[steps.length - 2];
          const card = el("div", "focal");
          const nums = el("span", "nums");
          nums.append(el("s", null, before.value), el("span", null, lastStep.value));
          const times = steps.length - 1;
          card.append(el("span", "name", run.focal.name), nums,
            el("span", "why", "Changed " + (times === 2 ? "twice" : times + " times") + " in this run: " + steps.slice(1, -1).map((step) => step.value + " at line " + step.line).join(", ") + ", then " + lastStep.value + " here."));
          under = card; underClass = " hot";
        }
      }
    } else if (run && run.kind === "mth" && run.frames[0].line === n) {
      row.classList.add("ran");
      gut.appendChild(el("span", "pdot big"));
      // The values themselves are in the Variables panel; here only the plain ones, as a hint after the line.
      const plain = [...run.frames[0].vals].filter(([name, value]) => name !== "this" && !asObject(value) && !asContainer(value)).slice(0, 5);
      const hint = el("div", "inlinevals");
      for (const [name, value] of plain) { hint.appendChild(el("span", "iv", name + " = " + (String(value).length > 40 ? String(value).slice(0, 40) + "…" : value))); }
      if (!plain.length) { hint.appendChild(el("span", "iv muted", "values are in Variables")); }
      under = hint;
    } else if (errFrames.some((frame) => frame.line === n)) {
      const frame = errFrames.find((candidate) => candidate.line === n);
      const thrown = run.frames[0] === frame;
      row.classList.add(thrown ? "hot" : "ran");
      gut.appendChild(el("span", "pdot " + (thrown ? "err" : "big")));
      const card = el("div", "vals" + (thrown ? " err" : ""));
      card.appendChild(thrown ? el("span", "msg", run.what) : el("span", "lbl", "The error passed through here, in " + frame.where.split(":")[0]));
      card.appendChild(varTable(frame.vals, thrown ? "err" : ""));
      under = card;
    } else if (!run) {
      // No run on screen: show where the watches are.
      const starting = here.filter((candidate) => candidate.line === n);
      const covering = here.filter((candidate) => candidate.endLine > candidate.line && n >= candidate.line && n <= candidate.endLine);
      if (covering.length) { gut.appendChild(el("span", "path faint" + (covering.some((c) => c.line === n) ? " start" : covering.every((c) => c.endLine === n) ? " end" : ""))); }
      if (starting.length === 1) {
        const mark = button("ring " + kind(starting[0]), null, () => go({ name: "class", className: cls.name, watchId: starting[0].id }));
        mark.title = title(starting[0]) + ", by " + starting[0].createdBy;
        mark.setAttribute("aria-label", "Open " + title(starting[0]));
        gut.appendChild(mark);
      } else if (starting.length > 1) {
        const mark = el("span", "count", starting.length);
        mark.title = starting.length + " watches start here: " + [...new Set(starting.map((candidate) => (mine(candidate) ? "yours" : candidate.createdBy)))].join(", ");
        gut.appendChild(mark);
      }
    }
    if (sel && n >= sel.from && n <= sel.to) { row.classList.add("sel"); }
    if (line.range) { chips.appendChild(el("span", "was", line.range)); }
    const text = highlight(line.text);
    // A long line leaves no room beside it: its values go on their own row below, where they can wrap.
    const below = chips.childNodes.length > 0 && line.text.length + chips.textContent.length > 70;
    if (below) { row.append(gut, num, text); } else { row.append(gut, num, text, chips); }
    box.appendChild(row);
    if (below) { chips.classList.add("below"); box.appendChild(underRow(chips, "", run && run.kind === "blk" && n < pathLast)); }
    if (run && run.kind === "blk" && n === pathFirst) {
      const incoming = [...run.frames[0].vals].filter(([name]) => name !== "this");
      if (incoming.length) {
        const card = el("div", "vals");
        card.appendChild(el("span", "lbl", "Coming in, before this block ran"));
        card.appendChild(varTable(incoming, ""));
        box.appendChild(underRow(card, "", n < pathLast));
      }
    }
    if (expanded.length) {
      const whole = el("div", "vals");
      whole.appendChild(varTable(expanded, ""));
      box.appendChild(underRow(whole, "", run && run.kind === "blk" && n < pathLast));
    }
    if (under) { box.appendChild(underRow(under, underClass, run && run.kind === "blk" && n < pathLast)); }
    if (sel && n === sel.to && !dragging) { box.appendChild(underRow(lineControl(), "", false)); }
  }
  return box;
}

function underRow(content, extra, onPath) {
  const row = el("div", "under" + extra);
  const gut = el("span", "gut");
  if (onPath) { gut.appendChild(el("span", "path")); }
  const body = el("div", "body");
  body.appendChild(content);
  row.append(gut, body);
  return row;
}

function lineControl() {
  const control = el("div", "linectl");
  const block = sel.to > sel.from;
  if (block && sel.to - sel.from > 60) {
    control.append(el("span", null, "A block can be at most 60 lines. Select fewer."), button("small", "Cancel", () => { sel = null; paint(); }));
    return control;
  }
  const when = el("input");
  when.value = sel.when || "";
  when.addEventListener("input", () => { sel.when = when.value; });
  when.placeholder = 'only when, e.g. total > 100 (optional)';
  when.setAttribute("aria-label", "Only when");
  const begin = button("primary small", block ? "Watch these lines, " + sel.from + "–" + sel.to : "Watch this line, " + sel.from, () => {
    const body = { kind: "line", line: sel.from, expr: [] };
    if (block) { body.endLine = sel.to; }
    if (when.value.trim()) { body.when = when.value.trim(); }
    start(body, cls.name);
  });
  begin.disabled = !me.write;
  const method = !block && cls.outline && cls.outline.methods ? cls.outline.methods.find((candidate) => candidate.line === sel.from && candidate.end > candidate.line && candidate.end - candidate.line <= 60) : null;
  if (method) {
    const whole = button("small", "Watch the whole method, " + method.line + "–" + method.end, () => {
      const body = { kind: "line", line: method.line, endLine: method.end, expr: [] };
      if (when.value.trim()) { body.when = when.value.trim(); }
      start(body, cls.name);
    });
    whole.disabled = !me.write;
    control.append(begin, whole);
  } else {
    control.appendChild(begin);
  }
  control.append(when, el("span", null, block ? "One watch for the whole block: you see which lines ran and what each one set." : "You see the values arriving at this line."),
    button("small", "Cancel", () => { sel = null; paint(); }));
  return control;
}

// ---- the runs of the open watch ----

function runsPanel(probe) {
  if (kind(probe) === "mth") { return inspector(probe); }
  const panel = el("aside", "panel runs");
  const k = kind(probe);
  const runsTitle = ptitle(k === "blk" ? "Runs through lines " + probe.line + "–" + probe.endLine : k === "err" ? "Errors caught" : "Captures", runs.length.toLocaleString());
  runsTitle.appendChild(foldButton("runs", "Captures"));
  panel.appendChild(runsTitle);
  if (runs.length === 0) { panel.appendChild(el("div", "empty", state(probe).text)); return panel; }
  const list = el("div", "stack");
  const pick = (run) => { runId = run.id; paint(); };
  if (k === "blk") {
    const groups = new Map();
    for (const run of runs) { if (!groups.has(run.key)) { groups.set(run.key, []); } groups.get(run.key).push(run); }
    const seg = el("div", "seg");
    for (const [key, label] of [["path", "By path, " + groups.size], ["latest", "Latest " + Math.min(200, runs.length)]]) {
      const option = button(null, label, () => { runMode = key; paint(); });
      option.setAttribute("aria-pressed", String(runMode === key));
      seg.appendChild(option);
    }
    panel.appendChild(seg);
    const union = [...new Set(runs.flatMap((run) => run.path))].sort((a, b) => a - b);
    const strip = (run) => { const node = el("span", "strip"); for (const n of union) { node.appendChild(el("i", run.path.includes(n) ? null : "off")); } return node; };
    const label = (run) => { const skipped = union.filter((n) => !run.path.includes(n)); return skipped.length === 0 ? "All " + union.length + " lines ran" : (skipped.length === 1 ? "Line " : "Lines ") + skipped.join(", ").replace(/, (\d+)$/, " and $1") + " did not run"; };
    const current = currentRun();
    const row = (run, count) => {
      const item = button("pathbtn", null, () => pick(run));
      item.setAttribute("aria-current", String(current && (runMode === "path" ? current.key === run.key : current === run)));
      const top = el("span", "row1");
      top.append(strip(run), el("b", null, count ? plural(count, "run") : clock(run.time)));
      const foot = el("span", "row3");
      foot.append(el("span", null, count ? "latest " + clock(run.time) : run.host), el("em", null, run.result ? run.result.name + " " + run.result.value : ""));
      item.append(top, el("span", "lbl", label(run)), foot);
      return item;
    };
    if (runMode === "path") { for (const members of [...groups.values()].sort((a, b) => b.length - a.length)) { list.appendChild(row(members.find((run) => run.focal) || members[members.length - 1], members.length)); } }
    else { for (const run of [...runs].reverse().slice(0, 200)) { list.appendChild(row(run, 0)); } }
    panel.appendChild(list);
    if (current && current.story && current.story.steps.length > 1) {
      const card = el("div", "steps");
      const lead = el("span", "lbl");
      lead.append(el("span", "mono", current.story.name), " in this run");
      const sequence = el("div", "seq");
      current.story.steps.forEach((step, index) => {
        if (index) { sequence.appendChild(el("span", "arrow", "→")); }
        const node = el("span", "st" + (index === current.story.steps.length - 1 ? " last" : ""));
        node.append(el("b", null, step.value), el("small", null, "line " + step.line));
        sequence.appendChild(node);
      });
      card.append(lead, sequence);
      panel.appendChild(card);
    }
    return panel;
  }
  const current = currentRun();
  for (const run of [...runs].reverse().slice(0, 200)) {
    const item = button("pathbtn", null, () => pick(run));
    item.setAttribute("aria-current", String(current === run));
    const top = el("span", "row1");
    top.append(el("span", "lbl" + (k === "err" ? " err" : ""), k === "err" ? run.what : "Hit " + clock(run.time)), el("b", null, k === "err" ? clock(run.time) : ""));
    item.appendChild(top);
    if (k !== "err") {
      const shown = [...run.frames[0].vals].filter(([name]) => name !== "this");
      const mini = el("div", "vmini");
      for (const [name, value] of shown.slice(0, 4)) {
        const flat = String(value);
        const object = asObject(flat);
        mini.append(el("span", "vk", name), el("span", "vv" + (flat === "***" ? " masked" : ""), object ? object.type + " {" + object.fields.length + (object.more ? "+" : "") + " fields}" : flat));
      }
      if (shown.length > 4) { mini.append(el("span", "vk", "…"), el("span", "vv nul", (shown.length - 4) + " more, open it on the code")); }
      if (shown.length === 0) { mini.appendChild(el("span", "vv nul", "no local variables")); }
      item.appendChild(mini);
    }
    if (k === "err") {
      const foot = el("span", "row3");
      foot.appendChild(el("span", null, run.frames.map((frame) => frame.where).join("  ←  ")));
      item.appendChild(foot);
    }
    list.appendChild(item);
  }
  panel.appendChild(list);
  if (k === "err" && current) {
    const simple = shortClass(cls.name).split("$")[0];
    const elsewhere = current.frames.filter((frame) => frame.where.split(".")[0] !== simple);
    if (elsewhere.length) {
      const card = el("div", "steps");
      card.appendChild(el("span", "lbl", "It also passed through other classes:"));
      for (const frame of elsewhere) { card.appendChild(el("span", "mono muted", frame.where)); }
      panel.appendChild(card);
    }
  }
  return panel;
}

// ---- all watches, for an application that has a thousand of them ----

function allMatching() {
  const wanted = all.search.trim().toLowerCase();
  return appProbes().filter((probe) => (all.whose === "everyone" || mine(probe)) && (!all.state || state(probe).key === all.state)
    && (!all.cls || probe["class"] === all.cls) && (!all.by || probe.createdBy === all.by)
    && (!wanted || (title(probe) + " " + probe["class"] + " " + probe.createdBy + " " + probe.line).toLowerCase().includes(wanted)))
    .sort((a, b) => (state(a).done ? 1 : 0) - (state(b).done ? 1 : 0) || b.hits - a.hits || parseInt(b.id.slice(1), 10) - parseInt(a.id.slice(1), 10));
}

function allView() {
  const page = el("div", "all");
  const total = appProbes();
  const filters = el("aside", "panel filters");
  const option = (field, value, label, count) => {
    const row = button("frow", null, () => { all[field] = all[field] === value && field !== "whose" ? "" : value; all.shown = 40; paint(); });
    row.setAttribute("aria-pressed", String(all[field] === value));
    row.append(el("span", "grow", label), el("em", null, count.toLocaleString()));
    return row;
  };
  filters.append(el("h4", null, "Whose"), option("whose", "mine", "Mine", total.filter(mine).length), option("whose", "everyone", "Everyone", total.length), el("h4", null, "State"));
  for (const [key, label] of [["capturing", "Capturing"], ["ready", "Ready"], ["waiting", "Waiting"], ["problem", "Problem"], ["finished", "Finished"]]) {
    filters.appendChild(option("state", key, label, total.filter((probe) => state(probe).key === key).length));
  }
  const top = (field, pick) => { const counts = new Map(); for (const probe of total) { counts.set(pick(probe), (counts.get(pick(probe)) || 0) + 1); } return [...counts].sort((a, b) => b[1] - a[1]); };
  const classes = top("cls", (probe) => probe["class"]), people = top("by", (probe) => probe.createdBy);
  filters.appendChild(el("h4", null, "Class"));
  for (const [name, count] of classes.slice(0, 6)) { filters.appendChild(option("cls", name, name, count)); }
  if (classes.length > 6) { filters.appendChild(el("h4", null, plural(classes.length, "class").replace("classs", "classes") + ": use the search")); }
  filters.appendChild(el("h4", null, "Started by"));
  for (const [name, count] of people.slice(0, 6)) { filters.appendChild(option("by", name, name, count)); }
  if (people.length > 6) { filters.appendChild(el("h4", null, people.length + " people: use the search")); }

  const list = el("section", "panel list");
  const head = el("div", "head");
  head.append(el("h1", null, "All watches in " + currentApp()),
    el("span", null, plural(total.length, "watch").replace("watchs", "watches") + ", " + total.filter((probe) => state(probe).key === "capturing").length + " capturing now"));
  const tools = el("div", "tools");
  const search = el("input");
  search.type = "search"; search.placeholder = "Search by class, method, line or person"; search.value = all.search;
  search.setAttribute("aria-label", "Search watches");
  search.addEventListener("input", () => { all.search = search.value; all.shown = 40; paint(); });
  tools.appendChild(search);
  list.append(head, tools, allList());
  page.append(filters, list);
  return page;
}

function allList() {
  const box = el("div", "stack");
  box.id = "all-list";
  const matching = allMatching();
  const shown = matching.slice(0, all.shown);
  for (const id of [...all.picked]) { if (!matching.some((probe) => probe.id === id)) { all.picked.delete(id); } }
  if (all.picked.size) {
    const bar = el("div", "selbar");
    const chosen = matching.filter((probe) => all.picked.has(probe.id));
    const halt = button("primary small", "Stop " + chosen.length, async () => { halt.disabled = true; for (const probe of chosen) { try { await send("/probes/" + encodeURIComponent(probe.id), "DELETE"); } catch (ignored) { /* the list shows what is left */ } } all.picked.clear(); refresh(); });
    halt.disabled = !me.write;
    bar.append(el("b", null, chosen.length + " selected"), el("span", null, chosen.filter(mine).length + " are yours"), button("small", "Clear", () => { all.picked.clear(); paint(); }), halt);
    box.appendChild(bar);
  }
  if (matching.length === 0) { box.appendChild(el("div", "empty", "No watch matches. Clear a filter on the left, or search for something else.")); return box; }
  const groups = new Map();
  for (const probe of shown) { if (!groups.has(probe["class"])) { groups.set(probe["class"], []); } groups.get(probe["class"]).push(probe); }
  const header = el("div", "arow head");
  header.append(el("span"), el("span", null, "Watch"), el("span", null, "State"), el("span", null, "Started by"), el("span", null, "Captured"), el("span", null, "Stops in"), el("span"));
  for (const [name, members] of groups) {
    const allOf = matching.filter((probe) => probe["class"] === name);
    const group = el("div", "grp");
    group.append(el("b", null, name), el("span", null, plural(allOf.length, "watch").replace("watchs", "watches") + ", " + allOf.filter((probe) => state(probe).key === "capturing").length + " capturing, "
      + plural(new Set(allOf.map((probe) => probe.createdBy)).size, "person").replace("persons", "people")), button(null, "Open the class", () => go({ name: "class", className: name, watchId: null })));
    box.append(group, header.cloneNode(true));
    for (const probe of members) {
      const where = state(probe);
      const row = el("div", "arow");
      const check = el("input");
      check.type = "checkbox"; check.checked = all.picked.has(probe.id);
      check.setAttribute("aria-label", "Select " + title(probe));
      check.addEventListener("change", () => { if (check.checked) { all.picked.add(probe.id); } else { all.picked.delete(probe.id); } paint(); });
      const name2 = el("span", "t", title(probe));
      if (where.say || where.done) { name2.appendChild(el("small", where.key === "problem" ? "bad" : null, where.text)); }
      name2.addEventListener("click", () => go({ name: "class", className: probe["class"], watchId: probe.id }));
      const st = el("span", "st");
      st.append(el("i", "dot " + (where.done ? "off" : where.key === "problem" ? "err" : where.key === "waiting" ? "mth" : kind(probe))), where.word);
      const halt = button("small", where.done ? "Remove" : "Stop", () => stop(probe));
      halt.disabled = !me.write;
      row.append(check, name2, st, el("span", mine(probe) ? "mine" : null, probe.createdBy), el("span", "mono", probe.hits.toLocaleString()), el("span", "muted", where.done ? "stopped" : left(probe)), halt);
      box.appendChild(row);
    }
  }
  const foot = el("div", "foot");
  foot.appendChild(el("span", null, "Showing " + shown.length + " of " + matching.length.toLocaleString()));
  if (matching.length > shown.length) { foot.appendChild(button(null, "Show the next 40", () => { all.shown += 40; paint(); })); }
  box.appendChild(foot);
  return box;
}

// ---- requests ----

const PAGE = 50;
const DAY_MS = 86400000;

async function loadRequests() {
  const app = currentApp();
  if (!app) { return; }
  if (reqs.app !== app) { Object.assign(reqs, { app: app, frame: 0, list: [], info: null, open: null, loaded: false, failure: "", page: 0, within: "" }); }
  const since = reqs.within ? "&since=" + encodeURIComponent(new Date(Date.now() - Number(reqs.within)).toISOString()) : "";
  const query = "app=" + encodeURIComponent(app) + "&limit=500" + (reqs.status ? "&status=" + reqs.status : "") + (reqs.method ? "&method=" + reqs.method : "") + (reqs.q ? "&q=" + encodeURIComponent(reqs.q) : "") + since;
  try {
    reqs.info = await api("/requests/settings?app=" + encodeURIComponent(app));
    reqs.list = await api("/requests?" + query);
    try { rp.targets = await api("/replay/targets?app=" + encodeURIComponent(app)); } catch (ignored) { rp.targets = null; }
    reqs.failure = "";
  } catch (failure) {
    reqs.failure = failure.status === 403 ? "You are not allowed to see this application's requests." : failure.status === 404 ? "This server does not keep requests." : "Could not load the requests: " + failure.message;
  }
  reqs.loaded = true;
}

async function openRequest(summary) {
  try { reqs.open = await api("/requests/" + encodeURIComponent(summary.id)); reqs.tab = ""; } catch (failure) { reqs.open = null; reqs.failure = "Could not open the request: " + failure.message; }
  paint(true);
}

function statusClass(request) { return request.error || request.status >= 500 ? "err" : request.status >= 400 ? "mth" : "off"; }

function ago(iso) {
  const seconds = Math.max(0, (Date.now() - new Date(iso).getTime()) / 1000);
  if (seconds < 60) { return "just now"; }
  if (seconds < 3600) { return Math.floor(seconds / 60) + " min ago"; }
  if (seconds < 86400) { return Math.floor(seconds / 3600) + " h ago"; }
  return Math.floor(seconds / 86400) + " d ago";
}

function inDays(iso, days) {
  const left = new Date(iso).getTime() + days * DAY_MS - Date.now();
  if (left <= 0) { return "expiring"; }
  if (left < 3600000) { return "in " + Math.max(1, Math.round(left / 60000)) + " min"; }
  if (left < DAY_MS) { return "in " + Math.round(left / 3600000) + " h"; }
  return "in " + Math.round(left / DAY_MS) + " days";
}

const keptUntil = (request) => new Date(new Date(request.received || request.time).getTime() + (reqs.info ? reqs.info.days : 5) * DAY_MS);
const dayLabel = (iso) => new Date(iso).toLocaleDateString([], { weekday: "short", day: "numeric", month: "short" });
const dateTime = (date) => date.toLocaleDateString([], { weekday: "short", day: "numeric", month: "short" }) + ", " + date.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", hour12: false });

// ---- sending requests again to a test environment
const rp = { confirm: "", targets: [], target: "", result: null, busy: false, check: null, days: 5, form: { name: "", url: "", token: "", allowChanges: false, testEnvironment: false }, showForm: false, error: "" };

const OUTCOMES = {
  exact: ["Exact", "ok"], diverged: ["Diverged", "warn"], notReproduced: ["Could not reproduce", "ok"],
  unreachable: ["Target did not answer", "err"], blocked: ["Not sent", "warn"]
};

function targetPicker() {
  const select = el("select");
  select.setAttribute("aria-label", "Test environment");
  for (const target of rp.targets) {
    const option = el("option", null, target.name + "  " + target.url);
    option.value = target.id;
    select.appendChild(option);
  }
  if (!rp.targets.some((target) => target.id === rp.target)) { rp.target = rp.targets[0] ? rp.targets[0].id : ""; }
  select.value = rp.target;
  select.addEventListener("change", () => { rp.target = select.value; });
  return select;
}

function noTargets() {
  const box = el("div", "note");
  box.textContent = me.allApplications && me.write
    ? "No test environment is listed for this application yet. Add one below; requests are only ever sent to places on this list."
    : "No test environment is listed for this application yet. An administrator adds one; requests are only ever sent to places on that list.";
  return box;
}

function replayPanel(request) {
  const panel = el("section", "panel rreplay");
  const head = el("div", "rreplayhead");
  head.append(el("b", null, "Send this request again"), el("span", "muted", "To a test environment from the list, never to production. Hidden values are sent as ***."));
  panel.appendChild(head);
  if (rp.targets === null) { panel.appendChild(el("div", "note", "This server does not replay requests.")); return panel; }
  if (rp.targets.length === 0) { panel.append(noTargets(), targetsAdmin()); return panel; }
  const row = el("div", "rreplayrow");
  const go = button("primary small", rp.busy ? "Sending..." : "Send again", async () => {
    rp.busy = true; rp.result = null; rp.error = ""; paint(true);
    try { rp.result = await send("/replay", "POST", { request: request.id, target: rp.target, confirmWrites: rp.confirm === request.id }); } catch (failure) { rp.error = failure.message; }
    rp.busy = false; paint(true);
  });
  go.disabled = rp.busy || !me.write;
  row.append(targetPicker(), go);
  panel.appendChild(row);
  if (rp.error) { panel.appendChild(el("div", "rerror", rp.error)); }
  if (rp.result && rp.result.request === request.id) {
    panel.appendChild(replayResult(rp.result));
    if (rp.result.writes) {
      const again = button("small", "Send anyway, I know it changes data there", async () => {
        rp.confirm = request.id; rp.busy = true; paint(true);
        try { rp.result = await send("/replay", "POST", { request: request.id, target: rp.target, confirmWrites: true }); } catch (failure) { rp.error = failure.message; }
        rp.busy = false; rp.confirm = ""; paint(true);
      });
      again.disabled = !me.write;
      panel.appendChild(again);
    }
  }
  panel.appendChild(targetsAdmin());
  return panel;
}

function replayResult(result) {
  const box = el("div", "rresult");
  const [label, tone] = OUTCOMES[result.outcome] || [result.outcome, ""];
  const top = el("div", "rresulttop");
  top.append(badge(label, tone), el("span", null, result.note || ""));
  box.appendChild(top);
  if (result.nowStatus !== undefined) {
    const facts = el("div", "rstrip");
    for (const [name, value] of [["Status then", String(result.wasStatus)], ["Status now", String(result.nowStatus)], ["Took", result.ms + " ms"], ["Target", result.target]]) {
      const item = el("div"); item.append(el("small", "muted", name), el("b", "mono", value)); facts.appendChild(item);
    }
    box.appendChild(facts);
    if (result.caution) { box.appendChild(el("div", "note", result.caution)); }
    if (result.nowBody) {
      const body = el("pre", "stackbox"); body.textContent = prettyBody(result.nowBody);
      box.append(el("div", "rbodyhead", "Answer now"), body);
    }
  }
  return box;
}

function targetsAdmin() {
  const wrap = el("div", "rtargets");
  if (!(me.allApplications && me.write)) { return wrap; }
  const header = el("div", "rreplayhead");
  header.append(el("b", null, "Test environments for " + currentApp()), button("small", rp.showForm ? "Close" : "Add one", () => { rp.showForm = !rp.showForm; paint(true); }));
  wrap.appendChild(header);
  for (const target of rp.targets || []) {
    const line = el("div", "rtarget");
    line.append(el("b", null, target.name), el("span", "mono muted", target.url + (target.allowChanges ? "  can receive changes" : "  reads only")),
      button("small", "Remove", async () => { try { await send("/replay/targets/remove", "POST", { app: currentApp(), id: target.id }); } catch (failure) { rp.error = failure.message; } await loadRequests(); paint(true); }));
    wrap.appendChild(line);
  }
  if (rp.showForm) {
    const form = el("div", "rform");
    const field = (label, key, type, hint) => {
      const input = el("input"); input.type = type || "text"; input.value = rp.form[key]; input.placeholder = hint || "";
      input.addEventListener("input", () => { rp.form[key] = input.value; });
      const row = el("label"); row.append(el("span", null, label), input); form.appendChild(row);
    };
    const check = (label, key) => {
      const input = el("input"); input.type = "checkbox"; input.checked = rp.form[key];
      input.addEventListener("change", () => { rp.form[key] = input.checked; });
      const row = el("label", "rcheck"); row.append(input, el("span", null, label)); form.appendChild(row);
    };
    field("Name", "name", "text", "staging");
    field("Address", "url", "text", "https://orders-test.internal:8080");
    field("Token the test environment expects (optional)", "token", "password");
    check("This is a test environment, not production", "testEnvironment");
    check("It has its own test data, so POST, PUT and DELETE may be sent to it", "allowChanges");
    const save = button("primary small", "Add test environment", async () => {
      try { await send("/replay/targets", "POST", Object.assign({ app: currentApp() }, rp.form)); rp.showForm = false; rp.form = { name: "", url: "", token: "", allowChanges: false, testEnvironment: false }; rp.error = ""; } catch (failure) { rp.error = failure.message; }
      await loadRequests(); paint(true);
    });
    form.appendChild(save);
    wrap.appendChild(form);
  }
  return wrap;
}

// ---- the database queries of an application, put together
const qs = { open: false, list: null, loadedFor: "" };

function queriesPanel() {
  const panel = el("section", "panel rreplay");
  const head = el("div", "rreplayhead");
  head.append(el("b", null, "Database queries of " + currentApp()), el("span", "muted", "Every query the stored requests ran, put together, worst first."),
    button("small", qs.open ? "Hide" : "Show", async () => {
      qs.open = !qs.open;
      if (qs.open && qs.loadedFor !== currentApp()) {
        try { qs.list = await api("/requests/queries?app=" + encodeURIComponent(currentApp())); qs.loadedFor = currentApp(); } catch (failure) { qs.list = []; reqs.failure = failure.message; }
      }
      paint(true);
    }));
  panel.appendChild(head);
  if (!qs.open) { return panel; }
  if (!qs.list || qs.list.length === 0) { panel.appendChild(el("div", "note", "No database calls were recorded yet. They appear for requests served after Lupa connected.")); return panel; }
  for (const query of qs.list.slice(0, 15)) {
    const line = el("div", "rquery");
    const top = el("div", "rresulttop");
    top.append(el("b", "mono", query.totalMs + " ms in " + plural(query.calls, "call")), el("span", "muted", "slowest " + query.maxMs + " ms, in " + plural(query.requests, "request")));
    if (query.oneByOne) { top.appendChild(badge("One query per row, up to " + query.mostInOneRequest + " in one request", "err")); }
    line.append(top, el("div", "mono", query.sql), el("small", "muted mono", (query.site ? query.site + "   " : "") + (query.endpoints || []).join(", ")));
    panel.appendChild(line);
  }
  return panel;
}

function limitsPanel(info) {
  const panel = el("div", "rfacts");
  const number = (value, label, min, max) => { const input = el("input"); input.type = "number"; input.min = String(min); input.max = String(max); input.value = String(value); input.setAttribute("aria-label", label); return input; };
  const slow = number(info.slowMs || 800, "Slow from milliseconds", 1, 600000);
  const space = number(info.maxMb || 2048, "Megabytes this application may use", 1, 102400);
  const saveMore = button("small", "Save", async () => {
    saveMore.disabled = true;
    try { await send("/requests/settings", "POST", { app: currentApp(), slowMs: Number(slow.value), maxMb: Number(space.value) }); reqs.failure = ""; } catch (failure) { reqs.failure = failure.message; }
    await loadRequests(); paint(true);
  });
  saveMore.disabled = !me.write;
  const more = el("span", "keep");
  more.append(el("label", null, "Slow from"), slow, el("span", null, "ms. Use at most"), space, el("span", null, "MB (" + Math.round((info.usedKb || 0) / 1024 * 10) / 10 + " used). Picked requests stay."), saveMore);
  panel.appendChild(more);
  const limit = el("input"); limit.type = "number"; limit.min = "1"; limit.max = "10000"; limit.value = String(info.perMinute || 60);
  limit.setAttribute("aria-label", "Requests stored per minute");
  const save = button("small", "Save", async () => {
    save.disabled = true;
    try { await send("/requests/settings", "POST", { app: currentApp(), perMinute: Number(limit.value) }); reqs.failure = ""; } catch (failure) { reqs.failure = failure.message; }
    await loadRequests(); paint(true);
  });
  save.disabled = !me.write;
  const keep = el("span", "keep");
  keep.append(el("label", null, "Store at most"), limit, el("span", null, "requests a minute from this application; the rest are counted and dropped"), save);
  panel.appendChild(keep);
  return panel;
}

function checkPanel() {
  const panel = el("section", "panel rreplay");
  const head = el("div", "rreplayhead");
  head.append(el("b", null, "Check a fix against real failures"), el("span", "muted", "Sends every request that ended in an exception again to a test environment and counts what is fixed."));
  panel.appendChild(head);
  if (rp.targets === null) { return el("div"); }
  if (rp.targets.length === 0) { panel.append(noTargets(), targetsAdmin()); return panel; }
  const row = el("div", "rreplayrow");
  const days = el("input"); days.type = "number"; days.min = "1"; days.max = "14"; days.value = String(rp.days);
  days.setAttribute("aria-label", "Days back");
  days.addEventListener("input", () => { rp.days = Number(days.value) || 5; });
  const running = rp.check && rp.check.state === "running";
  const go = button("primary small", running ? "Checking..." : "Check", async () => {
    rp.error = "";
    try { rp.check = await send("/replay/check", "POST", { app: currentApp(), target: rp.target, days: rp.days }); pollCheck(); } catch (failure) { rp.error = failure.message; }
    paint(true);
  });
  go.disabled = running || !me.write;
  row.append(targetPicker(), el("span", null, "failures of the last"), days, el("span", null, "days"), go);
  panel.appendChild(row);
  if (rp.error) { panel.appendChild(el("div", "rerror", rp.error)); }
  if (rp.check && rp.check.app === currentApp()) { panel.appendChild(checkResult(rp.check)); }
  return panel;
}

function pollCheck() {
  const id = rp.check && rp.check.id;
  const tick = async () => {
    if (!rp.check || rp.check.id !== id) { return; }
    try { rp.check = await api("/replay/check/" + id); } catch (ignored) { return; }
    paint(true);
    if (rp.check.state === "running") { setTimeout(tick, 1000); }
  };
  setTimeout(tick, 800);
}

function checkResult(check) {
  const box = el("div", "rresult");
  const total = check.total || 0;
  const top = el("div", "rresulttop");
  top.append(el("b", null, check.state === "running" ? "Checked " + check.done + " of " + total + "..." : check.state === "failed" ? "The check failed. " + (check.note || "") : total === 0 ? "No request ended in an exception in these days." : "Of " + total + " that threw an exception in the last " + check.days + " days:"));
  box.appendChild(top);
  if (total > 0) {
    const facts = el("div", "rstrip");
    for (const [name, value, tone] of [["Fixed", check.fixed, "ok"], ["Still wrong", check.stillWrong, "err"], ["Diverged", check.diverged, "warn"], ["Could not check", check.couldNotCheck, ""]]) {
      const item = el("div"); const number = el("b", "mono", String(value)); item.append(el("small", "muted", name), number); facts.appendChild(item);
    }
    box.appendChild(facts);
    for (const result of check.results || []) {
      const [label, tone] = OUTCOMES[result.outcome] || [result.outcome, ""];
      const line = el("div", "rtarget");
      line.append(badge(label, tone), el("b", "mono", result.method + " " + result.path), el("span", "muted", result.note || ""));
      box.appendChild(line);
    }
  }
  return box;
}

function badge(text, tone) { return el("span", "rbadge" + (tone ? " " + tone : ""), text); }

function requestsView() {
  if (reqs.open) { return requestDetail(reqs.open); }
  const page = el("div", "rpage");
  const info = reqs.info;
  const head = el("div", "rhead");
  const title = el("div");
  title.append(el("h1", null, "Requests"), el("span", "muted", "What clients sent to " + currentApp() + ". Stored by default, so you can open them and see what went wrong."));
  head.appendChild(title);
  page.appendChild(head);
  if (info) {
    const banner = el("div", "rbanner" + (info.capturing ? "" : " off"));
    banner.appendChild(el("b", null, info.capturing ? "Requests are stored for this app" : "Requests are not stored right now"));
    banner.appendChild(el("span", "muted", info.capturing ? "Passwords, tokens, cookies and keys are never kept. Bodies are kept only when the application turns that on (lupa.capture.bodies), and then with sensitive values hidden." : "Older requests stay until their date. Start storing and new requests show up here."));
    const toggle = button(info.capturing ? "small" : "primary small", info.capturing ? "Stop storing" : "Start storing requests", async () => {
      toggle.disabled = true;
      try { reqs.info = await send("/requests/settings", "POST", { app: currentApp(), capture: !info.capturing }); } catch (failure) { reqs.failure = failure.message; }
      paint(true);
    });
    toggle.disabled = !me.write;
    banner.appendChild(toggle);
    page.appendChild(banner);
    const facts = el("div", "rfacts");
    const oldest = info.oldestReceived ? new Date(new Date(info.oldestReceived).getTime() + info.days * DAY_MS) : null;
    facts.append(el("span", null, plural(info.count, "request") + " stored, kept " + info.days + " days" + (oldest ? ", the oldest expire " + dateTime(oldest) : "") + ". Expired requests are deleted."));
    if (me.allApplications && me.write) {
      const days = el("input");
      days.type = "number"; days.min = "1"; days.max = "14"; days.value = String(info.days);
      days.setAttribute("aria-label", "Days to keep requests");
      const save = button("small", "Save", async () => {
        save.disabled = true;
        try { await send("/requests/settings", "POST", { days: Number(days.value) }); reqs.failure = ""; } catch (failure) { reqs.failure = failure.message; }
        await loadRequests(); paint(true);
      });
      const keep = el("span", "keep");
      keep.append(el("label", null, "Keep for"), days, el("span", null, "days, all applications"), save);
      facts.appendChild(keep);
    }
    page.appendChild(facts);
    if (info.count > 0 && advanced()) { page.appendChild(checkPanel()); }
    page.appendChild(queriesPanel());
    page.appendChild(limitsPanel(info));
  }
  const body = el("div", "all");
  const filters = el("aside", "panel filters");
  const row = (field, value, label, count) => {
    const item = button("frow", null, () => { reqs[field] = reqs[field] === value ? "" : value; reqs.page = 0; loadRequests().then(() => paint(true)); });
    item.setAttribute("aria-pressed", String(reqs[field] === value));
    item.append(el("span", "grow", label), count === undefined ? el("span") : el("em", null, Number(count).toLocaleString()));
    return item;
  };
  filters.append(el("h4", null, "Time"),
    row("within", String(3600000), "Last hour", info && info.lastHour), row("within", String(DAY_MS), "Last 24 hours", info && info.lastDay), row("within", "", "Everything kept", info && info.count),
    el("h4", null, "Status"),
    row("status", "ok", "2xx and 3xx", info && info.ok), row("status", "4xx", "4xx", info && info.clientErrors), row("status", "5xx", "5xx", info && info.serverErrors),
    el("h4", null, "Why it deserves a look"),
    row("status", "error", "Ended in an exception", info && info.exceptions),
    row("status", "slow", "Slow, over " + (info ? info.slowMs : 800) + " ms", info && info.slow),
    row("status", "picked", "Picked, kept longer", info && info.picked),
    el("h4", null, "Method"), row("method", "GET", "GET"), row("method", "POST", "POST"), row("method", "PUT", "PUT"), row("method", "DELETE", "DELETE"));
  if (reqs.status || reqs.method || reqs.q || reqs.within) {
    filters.appendChild(button("small", "Clear filters", () => { Object.assign(reqs, { status: "", method: "", q: "", within: "", page: 0 }); loadRequests().then(() => paint(true)); }));
  }
  const list = el("section", "panel list");
  const tools = el("div", "tools");
  const search = el("input");
  search.type = "search"; search.placeholder = "Search the address, for example /orders"; search.value = reqs.q;
  search.setAttribute("aria-label", "Search requests");
  let waiting = null;
  search.addEventListener("input", () => { clearTimeout(waiting); waiting = setTimeout(() => { reqs.q = search.value.trim(); reqs.page = 0; loadRequests().then(() => fill()); }, 300); });
  tools.appendChild(search);
  list.append(tools, requestList());
  body.append(filters, list);
  page.appendChild(body);
  return page;
}

function requestList() {
  const box = el("div", "stack");
  box.id = "req-list";
  if (reqs.failure) { box.appendChild(el("div", "empty bad", reqs.failure)); return box; }
  if (reqs.list.length === 0) {
    const filtered = reqs.status || reqs.method || reqs.q || reqs.within;
    if (filtered) {
      box.appendChild(el("div", "empty", "No request matches these filters. " + (reqs.info ? plural(reqs.info.count, "stored request") + " are hidden by them." : "")));
      box.appendChild(button("primary small", "Clear filters", () => { Object.assign(reqs, { status: "", method: "", q: "", within: "", page: 0 }); loadRequests().then(() => paint(true)); }));
    } else if (!reqs.loaded) {
      box.appendChild(el("div", "empty", "Loading…"));
    } else if (reqs.info && !reqs.info.capturing) {
      box.appendChild(el("div", "empty", "Requests are not stored right now, and nothing was stored before."));
    } else {
      box.appendChild(el("div", "empty", "Waiting for the first request. " + currentApp() + " is connected and Lupa is ready. As soon as a client calls it, the request is stored and shows up here within a few seconds."));
      const sample = el("pre", "stackbox");
      sample.textContent = "curl http://<address of " + currentApp() + ">/<any endpoint>";
      box.appendChild(sample);
    }
    return box;
  }
  const pages = Math.ceil(reqs.list.length / PAGE);
  reqs.page = Math.min(reqs.page || 0, pages - 1);
  const shown = reqs.list.slice(reqs.page * PAGE, reqs.page * PAGE + PAGE);
  const header = el("div", "arow head rrow");
  header.append(el("span", null, "Time"), el("span", null, "Request"), el("span", null, "Status"), el("span", null, "Duration"), el("span", null, "Request id"), el("span", null, "Kept until"));
  box.appendChild(header);
  let day = "";
  for (const request of shown) {
    const label = dayLabel(request.time);
    if (label !== day) {
      day = label;
      const same = reqs.list.filter((other) => dayLabel(other.time) === label).length;
      const today = label === dayLabel(new Date().toISOString());
      const group = el("div", "rday");
      group.append(el("b", null, today ? "Today" : label), el("span", "muted", today ? label + ", " + plural(same, "request") : plural(same, "request")));
      box.appendChild(group);
    }
    const row = el("div", "arow rrow");
    row.tabIndex = 0;
    const open = () => openRequest(request);
    row.addEventListener("click", open);
    row.addEventListener("keydown", (event) => { if (event.key === "Enter") { open(); } });
    const when = el("span");
    when.append(el("b", "mono", clock(request.time)), el("small", "muted", ago(request.time)));
    const what = el("span", "t");
    what.appendChild(el("span", "mono", request.method + " " + request.path + (request.query ? "?" + request.query : "")));
    const tags = el("span", "tags");
    if (request.error) { tags.appendChild(badge(shortClass(request.error), "err")); }
    if (request.status >= 500) { tags.appendChild(badge("Status 5xx", "err")); }
    if (request.slow) { tags.appendChild(badge("Slow", "warn")); }
    if (request.picked) { tags.appendChild(badge("Picked", "ok")); }
    if (tags.childNodes.length) { what.appendChild(tags); }
    if (request.errorMessage) { what.appendChild(el("small", "bad", request.errorMessage)); }
    const status = el("span", "st");
    status.append(el("b", "mono", String(request.status || "-")), badge(request.error || request.status >= 500 ? "ERR" : request.status >= 400 ? "WARN" : "OK", request.error || request.status >= 500 ? "err" : request.status >= 400 ? "warn" : "ok"));
    const until = keptUntil(request);
    const keep = el("span");
    keep.append(el("span", null, dateTime(until)), el("small", "muted", inDays(until.toISOString(), 0)));
    row.append(when, what, status, el("span", "mono muted", request.ms.toLocaleString() + " ms"), el("span", "mono muted", request.id.split(".").pop()), keep);
    box.appendChild(row);
  }
  const foot = el("div", "foot");
  foot.appendChild(el("span", null, (reqs.page * PAGE + 1) + " to " + (reqs.page * PAGE + shown.length) + " of " + reqs.list.length.toLocaleString() + (reqs.list.length >= 500 ? " newest. Filter to narrow it down." : "")));
  if (pages > 1) {
    const previous = button("small", "Previous", () => { reqs.page--; paint(true); });
    previous.disabled = reqs.page === 0;
    const next = button("small", "Next", () => { reqs.page++; paint(true); });
    next.disabled = reqs.page >= pages - 1;
    foot.append(previous, el("span", "muted", "Page " + (reqs.page + 1) + " of " + pages), next);
  }
  box.appendChild(foot);
  return box;
}

function prettyBody(text) {
  try { return JSON.stringify(JSON.parse(text), null, 2); } catch (ignored) { return text; }
}

function logLines(lines) {
  const box = el("div", "stack");
  box.id = "rlogs";
  const level = reqs.level || "ALL", word = (reqs.logq || "").toLowerCase();
  for (const line of lines) {
    if ((level !== "ALL" && line.level !== level) || (word && !(line.text + " " + line.logger).toLowerCase().includes(word))) { continue; }
    const row = el("div", "rlog " + line.level.toLowerCase());
    row.append(el("span", "mono muted", "+" + line.ms + " ms"), el("b", "mono lv", line.level), el("span", "mono", shortClass(line.logger) + "  " + line.text));
    box.appendChild(row);
  }
  return box;
}

// A short account of what happened in one request, built only from what was stored, with a way to the proof.
// Everything that happened inside one request, in the order it happened: log lines, database calls, calls to other services, the failure.
function flowEvents(request) {
  const events = [];
  for (const line of request.logs || []) { events.push({ at: line.ms, kind: "log", tag: line.level, text: line.text, source: line.logger, site: line.site, error: line.level === "ERROR" }); }
  for (const call of request.calls || []) {
    events.push({ at: call.at || 0, kind: call.kind === "http" ? "http" : "db", tag: call.kind === "http" ? "HTTP" : "SQL", text: call.sql || "(SQL not known)", ms: call.ms, site: call.site, error: !!call.error,
      note: call.error ? call.error : call.kind === "http" ? (call.rows >= 0 ? "status " + call.rows : "") : (call.rows !== undefined ? call.rows + " row(s)" : "") });
  }
  if (request.error) { events.push({ at: request.ms, kind: "error", tag: "ERROR", text: shortClass(request.error) + (request.errorMessage ? ": " + request.errorMessage : ""), error: true, site: request.values && request.values[0] ? request.values[0].where + (request.values[0].line ? ":" + request.values[0].line : "") : "" }); }
  return events.sort((x, y) => x.at - y.at);
}

function flowView(request) {
  const box = el("div", "rflow");
  const events = flowEvents(request);
  box.appendChild(el("div", "note", "What the request did, in order. Log lines, database calls and calls to other services are always recorded; only the SQL and the address (without its query) are kept, never the values. Times are from the start of the request."));
  for (const event of events) {
    const row = el("div", "rfl " + event.kind + (event.error ? " bad" : ""));
    row.appendChild(el("span", "mono muted rat", "+" + event.at + " ms"));
    row.appendChild(el("b", "mono rtag", event.tag));
    const body = el("div", "rbody");
    body.appendChild(el("span", "mono", event.text));
    const meta = [event.ms !== undefined ? event.ms + " ms" : "", event.note || "", event.source || ""].filter(Boolean).join(" · ");
    if (meta) { body.appendChild(el("small", "muted", meta)); }
    if (event.site) { body.appendChild(el("small", "mono muted", event.site)); }
    row.appendChild(body);
    box.appendChild(row);
  }
  if (events.length === 0) { box.appendChild(el("div", "empty", "Nothing was recorded inside this request.")); }
  return box;
}

// Sending a stored request again is kept out of sight for now: open the page with ?advanced to see it.
function advanced() { return new URLSearchParams(location.search).has("advanced"); }

function whatHappened(request) {
  const box = el("section", "panel rsummary");
  const item = (text, tabKey, label) => {
    const row = el("div", "rsum");
    row.appendChild(el("span", null, text));
    if (tabKey) { row.appendChild(button("link small", label, () => { reqs.tab = tabKey; paint(true); })); }
    box.appendChild(row);
  };
  const failed = request.error || request.status >= 500;
  const frames = request.values || [];
  const calls = (request.calls || []).filter((call) => call.kind !== "http");
  const outside = (request.calls || []).filter((call) => call.kind === "http");
  const logErrors = (request.logs || []).filter((line) => line.level === "ERROR").length;
  if (request.error) {
    item("It failed with " + shortClass(request.error) + (request.errorMessage ? ": " + request.errorMessage : "") + ". The client got " + request.status + ".", "stack", "Stack");
    if (frames.length > 0) {
      const top = frames[0];
      const shown = top.vars.filter(([, value]) => value !== "***").slice(0, 4).map(([name, value]) => name + " = " + value);
      item("It happened in " + top.where + (top.line ? " at line " + top.line : "") + (shown.length ? ". At that moment: " + shown.join(", ") + "." : "."), "values", "Values at the error");
    } else {
      item("The values at the error were not captured this time. The next failure through the same code will have them.");
    }
  } else if (failed) {
    item("The server answered " + request.status + " without an exception that reached Lupa." + (logErrors ? " " + plural(logErrors, "error line") + " in the log." : ""), logErrors ? "logs" : null, "Logs");
  } else if (request.status >= 400) {
    item("The server refused it with " + request.status + ". This is a normal answer, not a crash." + (logErrors ? " " + plural(logErrors, "error line") + " in the log." : ""), logErrors ? "logs" : null, "Logs");
  }
  if (request.error && logErrors) { item(plural(logErrors, "error line") + " in the log of this request.", "logs", "Logs"); }
  if (calls.length > 0) {
    const total = calls.reduce((sum, call) => sum + call.ms, 0);
    const seen = new Map();
    for (const call of calls) { seen.set(call.sql, (seen.get(call.sql) || 0) + 1); }
    const repeated = [...seen.entries()].filter(([, times]) => times >= 5).sort((x, y) => y[1] - x[1])[0];
    if (repeated) {
      const where = (calls.find((call) => call.sql === repeated[0] && call.site) || {}).site;
      item("One query ran " + repeated[1] + " times" + (where ? ", from " + where : "") + " (one per row). One query for all the rows would replace them.", "calls", "Database");
    } else if (request.slow || total > request.ms / 2) {
      const slowest = calls.slice().sort((x, y) => y.ms - x.ms)[0];
      item("It took " + request.ms.toLocaleString() + " ms, " + total + " ms of it in " + plural(calls.length, "database call") + ". The slowest took " + slowest.ms + " ms" + (slowest.site ? ", from " + slowest.site : "") + ".", "calls", "Database");
    }
    if (!repeated && !(request.slow || total > request.ms / 2)) { item("It made " + plural(calls.length, "database call") + ", " + total + " ms in total.", "calls", "Database"); }
    if (calls.some((call) => /^\s*(insert|update|delete)/i.test(call.sql || ""))) { item("It changed data: " + calls.filter((call) => /^\s*(insert|update|delete)/i.test(call.sql || "")).length + " write statement(s) ran.", "calls", "Database"); }
  } else if (request.slow) {
    item("It was slow: " + request.ms.toLocaleString() + " ms. Database calls are recorded from the next request after a driver is first used.");
  }
  if (outside.length > 0) {
    const bad = outside.filter((call) => call.error || call.rows >= 400);
    const names = outside.slice(0, 3).map((call) => call.sql + " (" + call.ms + " ms)").join("; ");
    item("It called " + plural(outside.length, "other service") + ": " + names + (outside.length > 3 ? "..." : "") + "." + (bad.length ? " " + bad.length + " of them failed." : ""), "flow", "Flow");
  }
  if (box.childNodes.length === 0) { item("It finished normally in " + request.ms.toLocaleString() + " ms."); }
  return box;
}

// ---- tracing the next request like this one

function endpointShape(request) {
  return request.method + " " + String(request.path).replace(/\/[0-9]+(?=\/|$)/g, "/{id}").replace(/\/[0-9a-fA-F]{8}-[0-9a-fA-F-]{27}(?=\/|$)/g, "/{id}");
}

async function armTrace(request, mode, node) {
  const body = { app: currentApp(), endpoint: request.trace ? request.trace.endpoint : endpointShape(request), mode };
  if (mode === "lines") { body.class = node[1]; body.method = node[2]; body.from = node[3]; body.to = node[4]; }
  try { reqs.traceCmd = await send("/requests/trace", "POST", body); reqs.failure = ""; } catch (failure) { reqs.failure = failure.message; }
  pollTrace();
  paint(true);
}

function pollTrace() {
  clearTimeout(reqs.traceTimer);
  reqs.traceTimer = setTimeout(async () => {
    try { reqs.traceCmd = await api("/requests/trace?app=" + encodeURIComponent(currentApp())); } catch (ignored) { /* the next poll tries again */ }
    paint(true);
    if (reqs.traceCmd && reqs.traceCmd.state === "waiting") { pollTrace(); }
  }, 2000);
}

function traceBanner(request) {
  const command = reqs.traceCmd;
  if (!command || command.app !== currentApp() || command.endpoint !== (request.trace ? request.trace.endpoint : endpointShape(request))) { return null; }
  if (command.state === "captured" && command.requestId === request.id) { return null; }
  const box = el("div", "panel rtracebar");
  const what = command.mode === "lines" ? "the lines of " + shortClass(command.class) + "." + command.method : "the calls";
  if (command.state === "waiting") {
    box.appendChild(el("span", null, "Waiting for the next " + command.endpoint + " to record " + what + ". It is recorded when it arrives, for at most two minutes; nothing else is recorded."));
  } else if (command.state === "captured") {
    box.appendChild(el("span", null, "Recorded " + what + " of a request."));
    box.appendChild(button("primary small", "Open the trace", async () => { await openRequest({ id: command.requestId }); reqs.tab = "trace"; paint(true); }));
  } else {
    box.appendChild(el("span", null, "No " + command.endpoint + " came in for two minutes, so nothing was recorded."));
    box.appendChild(button("small", "Try again", () => armTrace(request, command.mode, command.mode === "lines" ? [0, command.class, command.method, command.from, command.to] : null)));
  }
  return box;
}

function traceView(request) {
  const trace = request.trace;
  const box = el("div", "rtrace");
  if (trace.mode === "lines") { return traceLines(request, trace, box); }
  const nodes = trace.nodes || [];
  box.appendChild(el("div", "note", "The methods of the application this request went through, in the order they were called, with how long each took. " +
    "Press Lines on a method to record it line by line, with its variables, on the next request like this one." + (trace.truncated ? " The trace was cut: it was longer than what is kept." : "")));
  const total = Math.max(1, request.ms);
  for (const node of nodes) {
    const row = el("div", "rnode");
    row.style.paddingLeft = (18 + node[0] * 18) + "px";
    const name = el("span", "mono rname");
    name.append(el("b", null, shortClass(node[1]) + "." + node[2]), el("small", "muted", " line " + node[3] + (node[4] > node[3] ? " to " + node[4] : "")));
    const bar = el("span", "rbar"); bar.style.width = Math.max(2, Math.min(100, (node[6] / total) * 100)) + "%";
    row.append(name, el("span", "mono muted rms", node[6] < 0 ? "..." : node[6] + " ms"), bar);
    if (me.write) { row.appendChild(button("link small", "Lines", () => armTrace(request, "lines", node))); }
    box.appendChild(row);
  }
  if (nodes.length === 0) { box.appendChild(el("div", "empty", "No method of the application ran in this request.")); }
  return box;
}

function traceLines(request, trace, box) {
  const hits = trace.lines || [];
  const command = reqs.traceCmd;
  box.appendChild(el("div", "note", "Every line of the method that ran in this request, in order, with the variables at that moment. Sensitive values are masked."
    + (trace.truncated ? " The trace was cut: it was longer than what is kept." : "")));
  if (hits.length === 0) { box.appendChild(el("div", "empty", "No line of that method ran in this request.")); return box; }
  const className = hits[0][1];
  reqs.src = reqs.src || {};
  if (!(className in reqs.src)) {
    reqs.src[className] = null;
    api("/source?app=" + encodeURIComponent(currentApp()) + "&class=" + encodeURIComponent(className)).then((found) => { reqs.src[className] = found; paint(true); }).catch(() => { reqs.src[className] = { found: false }; });
  }
  const source = reqs.src[className];
  const text = source && source.found && Array.isArray(source.lines) ? source.lines : null;
  box.appendChild(el("div", "rtitle mono", className + " , " + plural(hits.length, "line") + " ran"));
  const times = new Map();
  const last = new Map();
  for (const hit of hits) { times.set(hit[2], (times.get(hit[2]) || 0) + 1); last.set(hit[2], hit[3]); }
  const shown = [...times.keys()].sort((a, b) => a - b);
  if (text) {
    const lo = shown[0]; const hi = shown[shown.length - 1];
    for (let number = lo; number <= hi; number++) {
      const ran = times.has(number);
      const row = el("div", "rcode" + (ran ? " ran" : ""));
      row.append(el("span", "mono muted rno", String(number)), el("span", "mono rtxt", String(text[number - 1] === undefined ? "" : text[number - 1])));
      if (ran) {
        const vars = (last.get(number) || []).map(([name, value]) => name + " = " + value).join("   ");
        row.appendChild(el("small", "mono rvals", (times.get(number) > 1 ? "x" + times.get(number) + "   " : "") + vars));
      }
      box.appendChild(row);
    }
    box.appendChild(el("div", "note", "Lines in grey did not run. The variables shown are the ones at the last time the line ran."));
  } else {
    box.appendChild(el("div", "note", "The source of this class is not connected, so only the line numbers are shown. Start the server with --sources to see the code here."));
    for (const hit of hits) {
      const row = el("div", "rcode ran");
      row.append(el("span", "mono muted rno", "+" + hit[0] + " ms"), el("b", "mono rtxt", "line " + hit[2]), el("small", "mono rvals", hit[3].map(([name, value]) => name + " = " + value).join("   ")));
      box.appendChild(row);
    }
  }
  return box;
}

function requestDetail(request) {
  const page = el("div", "rpage");
  const crumbs = el("div", "crumbs muted");
  crumbs.append(el("span", null, currentApp()), " › ", button("link", "Requests", () => { reqs.open = null; paint(true); }), " › ", el("b", null, request.id.split(".").pop()));
  page.appendChild(crumbs);
  const index = reqs.list.findIndex((other) => other.id === request.id);
  const head = el("div", "rhead");
  const title = el("div");
  title.append(el("h1", null, request.method + " " + request.path));
  head.appendChild(title);
  const nav = el("div", "rnav");
  const go2 = (target) => { if (target) { openRequest(target); } };
  const newer = button("small", "Newer", () => go2(reqs.list[index - 1])); newer.disabled = index <= 0;
  const older = button("small", "Older", () => go2(reqs.list[index + 1])); older.disabled = index < 0 || index >= reqs.list.length - 1;
  const pick = button("small", request.picked ? "Unpick" : "Pick, keep it longer", async () => {
    try { reqs.open = await send("/requests/pick", "POST", { id: request.id, picked: !request.picked }); reqs.failure = ""; } catch (failure) { reqs.failure = failure.message; }
    await loadRequests(); paint(true);
  });
  pick.disabled = !me.write;
  const traceButton = button("small", "Trace the next one like this", () => armTrace(request, "tree", null));
  traceButton.disabled = !me.write || (reqs.traceCmd && reqs.traceCmd.state === "waiting" && reqs.traceCmd.app === currentApp());
  nav.append(traceButton, pick, newer, older, button("small", "Back to requests", () => { reqs.open = null; paint(true); }));
  head.appendChild(nav);
  page.appendChild(head);

  const failed = request.error || request.status >= 500;
  const strip = el("div", "rstrip");
  const fact = (label, value, extra) => { const item = el("div"); item.append(el("small", "muted", label), extra || el("b", "mono", value)); strip.appendChild(item); };
  const stat = el("b", "mono", String(request.status)); stat.appendChild(badge(failed ? "ERR" : request.status >= 400 ? "WARN" : "OK", failed ? "err" : request.status >= 400 ? "warn" : "ok"));
  fact("Status", "", stat);
  fact("Duration", request.ms.toLocaleString() + " ms");
  fact("Received", new Date(request.time).toLocaleString([], { weekday: "short", day: "numeric", month: "short", hour: "2-digit", minute: "2-digit", second: "2-digit", hour12: false }));
  fact("Request id", request.id.split(".").pop());
  fact("Instance", request.host);
  fact("Kept until", request.picked ? "Until you unpick it" : dateTime(keptUntil(request)));
  page.appendChild(strip);
  const bar = traceBanner(request);
  if (bar) { page.appendChild(bar); }
  page.appendChild(whatHappened(request));
  if (request.method && advanced()) { page.appendChild(replayPanel(request)); }

  const card = el("section", "panel list");
  if (request.error) {
    const banner = el("div", "rerror");
    banner.append(el("b", null, shortClass(request.error) + ": " + (request.errorMessage || "")), el("span", "muted", "Thrown inside the application and not caught before the entry point, so the client got " + request.status + "."));
    card.appendChild(banner);
  }
  const tabs = el("div", "rtabs");
  const flowCount = flowEvents(request).length;
  const dbCount = (request.calls || []).filter((call) => call.kind !== "http").length;
  const firstTab = request.trace ? "trace" : flowCount > 0 ? "flow" : "request";
  for (const [key, label] of [["flow", flowCount > 0 ? "Flow " + flowCount : ""], ["trace", request.trace ? "Trace" : ""], ["request", "Request"], ["response", "Response"], ["logs", "Logs" + (request.logs && request.logs.length ? " " + request.logs.length : "")], ["calls", dbCount ? "Database " + dbCount : ""], ["values", request.error ? "Values at the error" + (request.values && request.values.length ? " " + request.values.length : "") : ""], ["stack", request.error ? "Stack" : ""]]) {
    if (!label) { continue; }
    const tab = button("rtab", label, () => { reqs.tab = key; paint(true); });
    tab.setAttribute("aria-selected", String((reqs.tab || firstTab) === key));
    tabs.appendChild(tab);
  }
  card.appendChild(tabs);
  const tab = reqs.tab || firstTab;
  const line = (container, label, value, masked) => { const row = el("div", "dline c-fact"); row.append(el("span", "mono muted", label), masked ? badge(value, "mask") : el("span", "mono", value)); container.appendChild(row); };
  if (tab === "flow") {
    card.appendChild(flowView(request));
  } else if (tab === "trace" && request.trace) {
    card.appendChild(traceView(request));
  } else if (tab === "request") {
    const rows = el("div", "stack");
    line(rows, request.method, request.path + (request.query ? "?" + request.query : ""));
    for (const [name, value] of Object.entries(request.headers || {})) { line(rows, name, value); }
    line(rows, "Authorization", "Never stored", true);
    line(rows, "Cookie", "Never stored", true);
    if (request.requestBody) {
      const body = el("pre", "stackbox");
      body.textContent = prettyBody(request.requestBody);
      card.append(rows, el("div", "rbodyhead", "Body stored, masked" + (request.requestType ? " · " + request.requestType : "")), body);
    } else {
      card.append(rows, el("div", "note", "No body was stored. Bodies are kept only when the application is started with lupa.capture.bodies=true (Spring Boot starter). Query values with a sensitive name are replaced by ***."));
    }
  } else if (tab === "calls") {
    const calls = (request.calls || []).filter((call) => call.kind !== "http");
    const total = calls.reduce((sum, call) => sum + call.ms, 0);
    const seen = new Map();
    for (const call of calls) { seen.set(call.sql, (seen.get(call.sql) || 0) + 1); }
    const repeated = [...seen.entries()].filter(([, times]) => times >= 5).sort((x, y) => y[1] - x[1])[0];
    card.appendChild(el("div", "note", plural(calls.length, "database call") + ", " + total + " ms in total. Only the SQL is kept, never the values bound to it."));
    if (repeated) {
      const where = (calls.find((call) => call.sql === repeated[0] && call.site) || {}).site;
      const warning = el("div", "rerror");
      warning.append(el("b", null, "The same query ran " + repeated[1] + " times in this one request" + (where ? ", from " + where : "") + "."),
        el("span", "mono", repeated[0]),
        el("span", "muted", "This is one query per row (N+1). Read the rows with one query that takes all the ids at once (where id in (...)) or a join, and the " + repeated[1] + " calls become one."));
      card.appendChild(warning);
    }
    for (const call of calls) {
      const row = el("div", "rlog" + (call.error ? " error" : ""));
      row.append(el("span", "mono muted", call.ms + " ms"), el("b", "mono lv", call.kind + (call.rows !== undefined ? " " + call.rows : "")), el("span", "mono", call.sql || "(SQL not known)" + (call.error ? "  " + call.error : "")));
      if (call.site) { row.appendChild(el("small", "muted mono", call.site)); }
      card.appendChild(row);
    }
  } else if (tab === "logs") {
    const lines = request.logs || [];
    if (lines.length === 0) {
      card.appendChild(el("div", "empty", "No log lines were captured for this request. Lupa takes the lines the application writes through Logback or java.util.logging while it serves the request."));
    } else {
      const levels = ["ALL", ...new Set(lines.map((line) => line.level))];
      const bar = el("div", "rlogbar");
      const seg = el("div", "seg");
      for (const level of levels) {
        const count = level === "ALL" ? lines.length : lines.filter((line) => line.level === level).length;
        const option = button(null, level === "ALL" ? "All " + count : level.charAt(0) + level.slice(1).toLowerCase() + " " + count, () => { reqs.level = level; paint(true); });
        option.setAttribute("aria-pressed", String((reqs.level || "ALL") === level));
        seg.appendChild(option);
      }
      bar.appendChild(seg);
      const find = el("input"); find.type = "search"; find.placeholder = "Search these log lines..."; find.value = reqs.logq || "";
      find.addEventListener("input", () => { reqs.logq = find.value; const holder = $("rlogs"); if (holder) { holder.replaceWith(logLines(lines)); } });
      bar.appendChild(find);
      card.append(bar, logLines(lines));
    }
  } else if (tab === "values") {
    const frames = request.values || [];
    if (frames.length === 0) {
      card.appendChild(el("div", "empty", "No values were captured for this failure. Lupa starts watching the application's classes the first time a request fails in them, so the next failure that passes through the same code comes with the values of each method. The stack of this one is under Stack."));
    } else {
      const pick = Math.min(reqs.frame || 0, frames.length - 1);
      const body = el("div", "rframes");
      const side = el("div", "rstack");
      side.appendChild(el("h4", null, "Stack, top first"));
      frames.forEach((frame, index) => {
        const item = button("rframe", null, () => { reqs.frame = index; paint(true); });
        item.setAttribute("aria-pressed", String(index === pick));
        item.append(el("b", "mono", index + " " + frame.where), el("small", "muted", (frame.line ? "line " + frame.line + ", " : "") + plural(frame.vars.length, "variable")));
        side.appendChild(item);
      });
      const main = el("div", "rvars");
      const frame = frames[pick];
      main.appendChild(el("h4", null, "Frame " + pick + ": " + frame.where + (frame.line ? ", line " + frame.line : "")));
      main.appendChild(el("span", "muted", "Values when the exception was thrown. Sensitive ones are masked."));
      for (const [name, value] of frame.vars) {
        const row = el("div", "rvar");
        row.appendChild(el("span", "mono muted", name));
        row.appendChild(value === "***" ? badge("masked", "mask") : el("span", "mono val", value));
        main.appendChild(row);
      }
      if (frame.vars.length === 0) { main.appendChild(el("div", "empty", "This method has no local variables at that point.")); }
      body.append(side, main);
      card.appendChild(body);
      card.appendChild(el("div", "note", "Read only. These values were captured when the error happened. Nothing runs again."));
    }
  } else if (tab === "response") {
    const rows = el("div", "stack");
    line(rows, "Status", String(request.status));
    line(rows, "Duration", request.ms.toLocaleString() + " ms");
    if (request.responseBody) {
      const body = el("pre", "stackbox");
      body.textContent = prettyBody(request.responseBody);
      card.append(rows, el("div", "rbodyhead", "Response body, masked" + (request.responseType ? " · " + request.responseType : "")), body);
    } else {
      card.append(rows, el("div", "note", "No response body was stored."));
    }
  } else {
    const stack = el("pre", "stackbox");
    stack.textContent = request.stack || "";
    card.append(stack, button("small", "Copy stack trace", () => { try { navigator.clipboard.writeText(request.stack || ""); } catch (ignored) { /* the text can be selected by hand */ } }));
  }
  page.appendChild(card);
  return page;
}


// ---- the settings page: people and what is hidden ----

const prefs = { people: null, rules: null, failure: "", draft: null, dirty: false, note: "", tab: "masking" };

function adminHere() { return Boolean(me && me.allApplications && me.write); }

function listEditor(title, help, key, hint) {
  const box = el("div", "listed");
  box.appendChild(el("h4", null, title));
  box.appendChild(el("p", "hint", help));
  const chips = el("div", "chips");
  const draw = () => {
    chips.replaceChildren();
    for (const name of prefs.draft[key]) {
      const chip = el("span", "chip", name);
      if (adminHere()) {
        const gone = button("chipx", "×", () => { prefs.draft[key] = prefs.draft[key].filter((item) => item !== name); markDirty(); draw(); });
        gone.setAttribute("aria-label", "Remove " + name);
        chip.appendChild(gone);
      }
      chips.appendChild(chip);
    }
    if (prefs.draft[key].length === 0) { chips.appendChild(el("span", "muted", "Nothing in this list.")); }
  };
  draw();
  box.appendChild(chips);
  if (adminHere()) {
    const form = el("form", "addrow");
    const input = el("input");
    input.placeholder = hint;
    input.setAttribute("aria-label", title);
    input.autocomplete = "off";
    form.appendChild(input);
    form.appendChild(button("small", "Add"));
    form.lastChild.type = "submit";
    form.addEventListener("submit", (event) => {
      event.preventDefault();
      const added = input.value.split(",").map((part) => part.trim()).filter((part) => part && !prefs.draft[key].some((item) => item.toLowerCase() === part.toLowerCase()));
      if (added.length) { prefs.draft[key] = prefs.draft[key].concat(added); markDirty(); draw(); }
      input.value = "";
      input.focus();
    });
    box.appendChild(form);
  }
  return box;
}

function markDirty() { prefs.dirty = true; prefs.note = "Not saved yet."; const save = $("mask-save"); if (save) { save.disabled = false; $("mask-note").textContent = prefs.note; } }

const SHAPE_LABELS = [
  ["email", "E-mail addresses"], ["phone", "Phone numbers"], ["card", "Payment card numbers"], ["iban", "Bank account numbers (IBAN)"],
  ["token", "Web tokens and Bearer or Basic credentials"], ["urlLogin", "Name and password inside a web address"]];

function maskingSection() {
  const part = el("section", "setpart");
  part.appendChild(el("h2", null, "What is hidden"));
  part.appendChild(el("p", "hint", "A value whose name contains one of these shows as *** everywhere: variables, fields, headers and request bodies, for every connected application. Only the names in this list are hidden; a value under any other name is shown, whatever it looks like. Short names (under 5 letters) must match a whole word: \"pin\" hides user_pin, not shipping."));
  if (!prefs.rules) { part.appendChild(el("div", "empty", prefs.failure || "Loading…")); return part; }
  const merged = (rules) => Array.from(new Set(rules.names.concat(rules.bodyNames)));
  if (!prefs.draft) { prefs.draft = { names: merged(prefs.rules), shapes: Object.assign({}, prefs.rules.shapes) }; }
  const grid = el("div", "setgrid one");
  grid.appendChild(listEditor("Hidden names", "", "names", "password, salary, passport number"));
  part.appendChild(grid);
  if (adminHere()) {
    const row = el("div", "saverow");
    const save = button("primary", "Save", async () => {
      save.disabled = true;
      try {
        const names = prefs.draft.names;
        prefs.rules = await send("/settings/masking", "POST", { names: names, bodyNames: names, showOnly: prefs.rules.showOnly, shapes: prefs.rules.shapes });
        prefs.draft = null; prefs.dirty = false;
        prefs.note = "Saved. Connected applications pick it up within a few seconds.";
        refreshSettings(true);
      } catch (failure) { save.disabled = false; $("mask-note").textContent = failure.message; $("mask-note").classList.add("bad"); }
    });
    save.id = "mask-save"; save.disabled = !prefs.dirty;
    const note = el("span", "muted", prefs.note); note.id = "mask-note";
    const reset = button("small", "Show everything", () => {
      prefs.draft = { names: merged(prefs.rules.defaults), shapes: Object.assign({}, prefs.rules.defaults.shapes) };
      prefs.dirty = true; prefs.note = "Not saved yet.";
      refreshSettings(true);
    });
    row.appendChild(save); row.appendChild(reset); row.appendChild(note);
    part.appendChild(row);
    part.appendChild(el("p", "hint", "Nothing is hidden except the names in this list. Removing a name shows its values. An agent that has not reached this server yet hides sensitive-looking names until it does."));
  }
  return part;
}

// An administrator sets a new password for someone else; everything that person is signed in to ends.
function resetForm(name) {
  const form = el("form", "form resetform");
  const label = el("label", null, "New password for " + name);
  const input = el("input"); input.type = "password"; input.required = true; input.minLength = 8; input.autocomplete = "new-password";
  label.appendChild(input); form.appendChild(label);
  const save = el("button", "primary", "Set password"); save.type = "submit";
  const cancel = button(null, "Cancel", () => { prefs.resetting = null; painted = ""; paint(true); });
  const row = el("div", "row"); row.append(save, cancel); form.appendChild(row);
  form.appendChild(el("p", "hint", name + " is signed out everywhere and signs in again with the new password."));
  const result = el("p", "problem"); result.setAttribute("role", "status"); form.appendChild(result);
  form.addEventListener("submit", async (event) => {
    event.preventDefault();
    try {
      await send("/people/" + encodeURIComponent(name) + "/password", "POST", { password: input.value });
      prefs.resetting = null;
      prefs.peopleNote = "The password of " + name + " is changed. " + name + " is signed out everywhere.";
      refreshSettings(true);
    } catch (failure) { result.textContent = failure.message; }
  });
  return form;
}

// Everyone changes their own password here; it asks for the current one and signs the other sessions out.
function accountSection() {
  const part = el("section", "setpart");
  part.appendChild(el("h2", null, "Your account"));
  part.appendChild(el("p", "hint", "Signed in as " + me.name + ". Changing your password signs you out everywhere else."));
  if (!token || !token.startsWith("s_")) {
    part.appendChild(el("div", "empty", "You are signed in with a token that was given when the server started. It has no password to change here."));
    return part;
  }
  const form = el("form", "form personform");
  const field = (text, autocomplete) => { const label = el("label", null, text); const input = el("input"); input.type = "password"; input.required = true; input.autocomplete = autocomplete; label.appendChild(input); form.appendChild(label); return input; };
  const current = field("Current password", "current-password");
  const next = field("New password (at least 8 characters)", "new-password"); next.minLength = 8;
  const again = field("New password again", "new-password"); again.minLength = 8;
  const save = el("button", "primary", "Change password"); save.type = "submit"; form.appendChild(save);
  const result = el("p", "problem"); result.id = "account-result"; result.setAttribute("role", "status");
  form.addEventListener("submit", async (event) => {
    event.preventDefault();
    result.classList.remove("ok");
    if (next.value !== again.value) { result.textContent = "The two new passwords are not the same."; return; }
    try {
      await send("/me/password", "POST", { current: current.value, password: next.value });
      current.value = next.value = again.value = "";
      result.classList.add("ok");
      result.textContent = "Your password is changed. Your other sessions are signed out.";
    } catch (failure) { result.textContent = failure.message; }
  });
  part.appendChild(form);
  part.appendChild(result);
  return part;
}

function peopleSection() {
  const globalApps = apps;
  const part = el("section", "setpart");
  part.appendChild(el("h2", null, "People"));
  part.appendChild(el("p", "hint", "Everyone who can sign in here with a name and a password."));
  if (!adminHere()) { part.appendChild(el("div", "empty", "Only someone who can see and change every application manages people.")); return part; }
  const list = el("div", "peoplelist");
  if (!prefs.people) { list.appendChild(el("div", "empty", "Loading…")); }
  else {
    list.appendChild(dline("c-people", ["Name", "Sees", "", ""], true));
    for (const person of prefs.people) {
      const remove = button("small", "Remove", async () => {
        try { await send("/people/" + encodeURIComponent(person.name), "DELETE"); } catch (failure) { $("people-result").textContent = failure.message; }
        refreshSettings(true);
      });
      remove.disabled = person.name === me.name;
      remove.setAttribute("aria-label", "Remove " + person.name);
      const reset = button("small", "Set password", () => { prefs.resetting = prefs.resetting === person.name ? null : person.name; painted = ""; paint(true); });
      reset.disabled = person.name === me.name;
      reset.setAttribute("aria-label", "Set a new password for " + person.name);
      reset.setAttribute("aria-expanded", String(prefs.resetting === person.name));
      const actions = el("span", "rowactions"); actions.append(reset, remove);
      list.appendChild(dline("c-people", [person.name, person.apps.length ? person.apps.join(", ") : "every application", person.write === false ? "can look, cannot change" : "", actions]));
      if (prefs.resetting === person.name) { list.appendChild(resetForm(person.name)); }
    }
  }
  part.appendChild(list);
  part.appendChild(el("h3", null, "Add a person"));
  const form = el("form", "form personform");
  const field = (text, attrs) => { const label = el("label", null, text); const input = el("input"); Object.assign(input, attrs); label.appendChild(input); form.appendChild(label); return input; };
  const name = field("Name", { required: true, autocomplete: "off" });
  const password = field("Password", { type: "password", required: true, autocomplete: "new-password", minLength: 8 });
  const roleLabel = el("label", null, "Role");
  const role = el("select");
  for (const [value, text] of [["change", "Can look and change watches"], ["look", "Can only look"]]) { const option = el("option", null, text); option.value = value; role.appendChild(option); }
  roleLabel.appendChild(role); form.appendChild(roleLabel);
  // Access: every application, or a chosen few from the ones that exist.
  const known = Array.from(new Set((globalApps || []).map((item) => item.app).concat((prefs.people || []).flatMap((person) => person.apps)))).sort();
  const access = el("fieldset", "access");
  access.appendChild(el("legend", null, "Access"));
  const choose = new Set();
  let everything = true;
  const all = el("input"); all.type = "radio"; all.name = "access"; all.checked = true;
  const some = el("input"); some.type = "radio"; some.name = "access";
  const list2 = el("div", "applist");
  const drawList = () => {
    list2.hidden = everything;
    list2.replaceChildren();
    if (known.length === 0) { list2.appendChild(el("span", "muted", "No application has connected yet.")); }
    for (const application of known) {
      const row = el("label", "check"); const box = el("input"); box.type = "checkbox"; box.checked = choose.has(application);
      box.addEventListener("change", () => { if (box.checked) { choose.add(application); } else { choose.delete(application); } count.textContent = choose.size ? choose.size + " selected" : "none selected"; });
      row.append(box, document.createTextNode(" " + application)); list2.appendChild(row);
    }
  };
  const count = el("span", "muted", "none selected");
  all.addEventListener("change", () => { everything = true; drawList(); });
  some.addEventListener("change", () => { everything = false; drawList(); });
  const allRow = el("label", "check"); allRow.append(all, document.createTextNode(" Every application, including ones that connect later"));
  const someRow = el("label", "check"); someRow.append(some, document.createTextNode(" Only these applications "), count);
  access.append(allRow, someRow, list2);
  form.appendChild(access);
  drawList();
  const add = el("button", "primary", "Add person"); add.type = "submit"; form.appendChild(add);
  form.addEventListener("submit", async (event) => {
    event.preventDefault();
    if (!everything && choose.size === 0) { $("people-result").textContent = "Pick at least one application, or choose every application."; return; }
    try {
      await send("/people", "POST", { name: name.value.trim(), password: password.value, write: role.value === "change", apps: everything ? [] : Array.from(choose) });
      $("people-result").textContent = "";
      refreshSettings(true);
    } catch (failure) { $("people-result").textContent = failure.message; }
  });
  part.appendChild(form);
  const result = el("p", "problem"); result.id = "people-result"; result.setAttribute("role", "status"); part.appendChild(result);
  if (prefs.peopleNote) { result.textContent = prefs.peopleNote; result.classList.add("ok"); prefs.peopleNote = ""; }
  return part;
}

function appearanceSection() {
  const part = el("section", "setpart appearance");
  part.appendChild(el("h2", null, "Appearance"));
  part.appendChild(el("p", "hint", "Follow your system light or dark setting, or choose one. Your choice is remembered on this device."));
  const seg = el("div", "seg");
  for (const pair of [["system", "System"], ["light", "Light"], ["dark", "Dark"]]) {
    const choice = button("", pair[1], () => setThemeChoice(pair[0]));
    choice.setAttribute("data-theme-choice", pair[0]);
    choice.setAttribute("aria-pressed", String(themeChoice() === pair[0]));
    seg.appendChild(choice);
  }
  part.appendChild(seg);
  return part;
}

function settingsView() {
  const page = el("div", "settings");
  page.id = "settings-page";
  const head = el("div", "sethead");
  head.appendChild(el("h1", null, "Settings"));
  const tabs = el("div", "settabs");
  for (const pair of [["masking", "What is hidden"], ["people", "People"], ["account", "Your account"]]) {
    const tab = button("settab", pair[1], () => { prefs.tab = pair[0]; painted = ""; paint(true); });
    tab.setAttribute("aria-selected", String(prefs.tab === pair[0]));
    tabs.appendChild(tab);
  }
  head.appendChild(tabs);
  page.appendChild(head);
  page.appendChild(appearanceSection());
  page.appendChild(prefs.tab === "people" ? peopleSection() : prefs.tab === "account" ? accountSection() : maskingSection());
  if (!prefs.rules && !prefs.failure) { refreshSettings(false); }
  return page;
}

// Loads what the page shows, then draws the page again; a draft that is being edited stays as it is.
async function refreshSettings(redraw) {
  prefs.failure = "";
  try { prefs.rules = await api("/settings/masking"); } catch (failure) { prefs.failure = "Could not load: " + failure.message; }
  if (adminHere()) { try { prefs.people = await api("/people"); } catch (ignored) { prefs.people = []; } }
  if (view.name === "settings") { painted = ""; paint(true); }
}

// ---- the drawer: instances and history ----

function dline(columns, cells, head) {
  const node = el("div", "dline " + columns + (head ? " head" : ""));
  for (const cell of cells) { node.appendChild(typeof cell === "string" || typeof cell === "number" ? el("span", null, cell) : cell); }
  return node;
}

function renderInstances() {
  const box = $("apps");
  box.replaceChildren();
  if (apps.length === 0) { box.appendChild(el("div", "empty", "No application has connected yet.")); }
  box.appendChild(button("primary", "Connect an application", () => { closeDrawer(); found = null; go({ name: "connect" }); }));
  for (const app of apps) {
    for (const agent of app.agents) {
      box.appendChild(dline("c-inst", [el("i", "dot " + (agent.online ? "mth" : "err")), app.app, el("span", "mono muted", agent.host + ", process " + agent.pid + (agent.commit ? ", commit " + agent.commit : "")), agent.online ? "running" : "not responding",
        agent.online ? button("small", "Disconnect", () => leave(agent.agent, app.app + " on " + agent.host)) : el("span")]));
    }
  }
}

async function renderHistory() {
  const box = $("audit");
  try {
    const audit = await api("/audit?limit=200");
    const words = { "probe.create": "started watching", "probe.delete": "stopped watching", "events.read": "looked at captured values", "account.create": "added a person", "account.delete": "removed a person", "masking.update": "changed what is hidden" };
    box.replaceChildren(dline("c-audit", ["Time", "Who", "Did what", "Details"], true));
    for (const entryRow of audit.reverse()) { box.appendChild(dline("c-audit", [el("span", "mono muted", clock(entryRow.time)), entryRow.user, words[entryRow.action] || entryRow.action, el("span", "mono muted", entryRow.detail)])); }
  } catch (failure) {
    box.replaceChildren(el("div", "empty", failure.status === 403 ? "Only people who can see every application can read the history." : "Could not load: " + failure.message));
  }
}

function openDrawer(tab) {
  drawerTab = tab || drawerTab;
  $("drawer").classList.remove("hidden");
  $("scrim").classList.remove("hidden");
  for (const node of document.querySelectorAll(".tab")) { node.setAttribute("aria-selected", String(node.getAttribute("data-tab") === drawerTab)); }
  for (const name of ["instances", "history"]) { $("pane-" + name).classList.toggle("hidden", name !== drawerTab); }
  if (drawerTab === "instances") { renderInstances(); }
  if (drawerTab === "history") { renderHistory(); }
}

function closeDrawer() {
  $("drawer").classList.add("hidden");
  $("scrim").classList.add("hidden");
}

// ---- signing in and out ----

function showSetup() {
  $("setup-field").classList.toggle("hidden", !setup);
  $("signin-lead").textContent = setup ? "Create the first account" : "Sign in";
  $("signin-button").textContent = setup ? "Create account" : "Sign in";
}

function signOut(message) {
  if (token && token.startsWith("s_")) { fetch("/session", { method: "DELETE", headers: { Authorization: "Bearer " + token } }).catch(() => {}); }
  token = null; me = null; cls = null; runs = []; view = { name: "home" };
  try { sessionStorage.removeItem("lupa.session"); } catch (ignored) { /* nothing stored */ }
  if (timer) { clearInterval(timer); timer = null; }
  closeDrawer();
  $("screen").classList.add("hidden");
  $("signin").classList.remove("hidden");
  $("signin-status").textContent = message || "";
  $("password").value = "";
  $("token").value = "";
}

async function enter(candidate) {
  token = candidate;
  try { me = await api("/me"); }
  catch (failure) { signOut(failure.status === 401 ? "That token was not accepted." : "Could not reach the server: " + failure.message); return; }
  try { sessionStorage.setItem("lupa.session", token); } catch (ignored) { /* stays for this page only */ }
  $("signin").classList.add("hidden");
  $("screen").classList.remove("hidden");
  const who = me.write ? me.name : me.name + " (can look, cannot change)";
  $("who").textContent = who;
  $("who2").textContent = who;
  $("open-prefs").classList.remove("hidden");
  await refresh();
  view = fromHash();
  await mount();
  if (timer) { clearInterval(timer); }
  timer = setInterval(refresh, 4000);
}

$("connect").addEventListener("submit", async (event) => {
  event.preventDefault();
  const body = { name: $("name").value.trim(), password: $("password").value };
  if (setup) { body.setupCode = $("setup-code").value.trim(); }
  try {
    const response = await fetch("/session", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body) });
    const answer = await response.json();
    if (!response.ok) { $("signin-status").textContent = response.status === 401 ? "The name or the password is not right." : answer.error; return; }
    setup = false;
    showSetup();
    $("signin-status").textContent = "";
    await enter(answer.token);
  } catch (failure) { $("signin-status").textContent = "Could not reach the server: " + failure.message; }
});
$("connect-token").addEventListener("submit", (event) => { event.preventDefault(); if ($("token").value.trim()) { enter($("token").value.trim()); } });
$("disconnect").addEventListener("click", () => signOut());
$("app").addEventListener("change", () => { cls = null; all.picked.clear(); all.cls = ""; all.by = ""; go({ name: "home" }); refresh(); });
finder($("find"), $("palette"));
window.addEventListener("popstate", () => { if (me) { view = fromHash(); mount(); } });
window.addEventListener("mouseup", () => { if (dragging) { dragging = false; paint(true); } });
document.addEventListener("keydown", (event) => {
  const typing = /^(INPUT|SELECT|TEXTAREA)$/.test(document.activeElement ? document.activeElement.tagName : "");
  if (event.key === "/" && !typing && me) { event.preventDefault(); ($("home-find") || $("find")).focus(); }
  if (event.key === "Escape") { closeDrawer(); if (sel) { sel = null; paint(); } }
});
document.addEventListener("click", (event) => { if (document.contains(event.target) && !event.target.closest(".finder")) { for (const node of document.querySelectorAll(".palette")) { node.classList.add("hidden"); } } });
applyTheme();
$("theme").addEventListener("click", () => setThemeChoice(themeDark() ? "light" : "dark"));
const colorScheme = window.matchMedia("(prefers-color-scheme: dark)");
const followSystemTheme = () => { if (themeChoice() === "system") { applyTheme(); } };
if (colorScheme.addEventListener) { colorScheme.addEventListener("change", followSystemTheme); }
else if (colorScheme.addListener) { colorScheme.addListener(followSystemTheme); }
$("health").addEventListener("click", () => openDrawer("instances"));
$("connect-app").addEventListener("click", () => { found = null; go({ name: "connect" }); });
$("open-requests").addEventListener("click", () => go({ name: "requests" }));
$("open-settings").addEventListener("click", () => openDrawer());
$("open-prefs").addEventListener("click", () => go({ name: "settings" }));
$("close-settings").addEventListener("click", closeDrawer);
$("scrim").addEventListener("click", closeDrawer);
for (const tab of document.querySelectorAll(".tab")) { tab.addEventListener("click", () => openDrawer(tab.getAttribute("data-tab"))); }
(async () => {
  try {
    const first = await (await fetch("/session")).json();
    setup = Boolean(first.firstAccountNeeded);
  } catch (ignored) { /* the sign-in attempt will say what is wrong */ }
  showSetup();
  let saved = null;
  try { saved = sessionStorage.getItem("lupa.session"); } catch (ignored) { saved = null; }
  if (saved) { enter(saved); }
})();
