"use strict";
// The web screen. The class is the surface: its source is shown, watches are put on its lines, and
// what a run captured is laid over the code. Every piece of the page is built from text nodes, so
// captured values and source text are never run as markup.

let token = null, me = null, timer = null, setup = false;
let apps = [], probes = [];
let view = { name: "home" };          // home | class | all
let cls = null;                        // the open class: { name, source, outline }
let sel = null;                        // selected lines: { from, to }
let runs = [], runsFor = null, runId = null, runMode = "path";
let whose = "mine", drawerTab = "instances", searchTimer = null, dragging = false, painted = "";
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
  if (probe.agents.length === 0) { return { key: "waiting", word: "Waiting", say: true, text: "Waiting for an instance to pick it up." }; }
  if (statuses.includes("LINE_NOT_FOUND")) { return { key: "problem", word: "Problem", done: true, say: true, text: "There is no code on line " + probe.line + ". This file may differ from what is running." }; }
  if (failed) { return { key: "problem", word: "Problem", done: true, say: true, text: "Could not be applied: " + (failed.note || "the application refused the change") + "." }; }
  if (statuses.every((status) => status === "EXPIRED")) { return { key: "finished", word: "Finished", done: true, text: "It captured what it was asked to." }; }
  if (probe.hits === 0 && statuses.includes("PENDING")) { return { key: "waiting", word: "Waiting", say: true, text: "The application has not used this class yet." }; }
  if (probe.hits === 0) { return { key: "ready", word: "Ready", text: moved ? "Ready (" + moved + "). Nothing has run through it yet." : "Ready. Nothing has run through it yet." }; }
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
      const frame = { where: event.location, line: lineOf(event.location), vals: values(event.text) };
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
  const hash = next.name === "class" ? "#/class/" + encodeURIComponent(next.className) + (next.watchId ? "/" + encodeURIComponent(next.watchId) : "") : next.name === "all" ? "#/all" : next.name === "connect" ? "#/connect" : "#/";
  if (location.hash !== hash) { history.pushState(null, "", hash); }
  mount();
}

function fromHash() {
  const parts = location.hash.replace(/^#\/?/, "").split("/").map(decodeURIComponent);
  if (parts[0] === "class" && parts[1]) { return { name: "class", className: parts[1], watchId: parts[2] || null }; }
  if (parts[0] === "all") { return { name: "all" }; }
  if (parts[0] === "connect") { return { name: "connect" }; }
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
  $("top-finder").classList.toggle("hidden", view.name === "home");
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
  const signature = JSON.stringify([view, currentApp(), apps.length, connecting() && [found, way, joining], whose, runMode, runId, runs.length, all.whose, all.state, all.cls, all.by, all.search, all.shown, [...all.picked],
    sel && [sel.from, sel.to], cls && [cls.name, Boolean(cls.source), Boolean(cls.outline)], appProbes().map((probe) => [probe.id, probe.hits, state(probe).key, left(probe)])]);
  if (signature === painted && !force) { return; }
  painted = signature;
  const typing = !force && document.activeElement && /^(INPUT|SELECT)$/.test(document.activeElement.tagName) && $("view").contains(document.activeElement);
  if (typing && connecting()) { return; }
  if (typing && view.name !== "class") { fill(); return; }
  if (typing) { return; }
  const box = $("view");
  const top = window.scrollY;
  box.replaceChildren(connecting() ? connectView() : view.name === "class" ? classView() : view.name === "all" ? allView() : homeView());
  window.scrollTo(0, top);
}

// Home and All watches keep their search field while typing; only their lists are drawn again.
function fill() {
  if (view.name === "home" && $("home-lists")) { $("home-lists").replaceWith(homeLists()); }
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

let found = null, way = "any", joining = null;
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

  const ways = {
    any: ["Any program, one command", "Unpack lupa-agent.zip next to the program and put lupa run in front of the command you already use. It works the same for Java and for Python, and for a command that starts both.",
      "./lupa-agent/lupa run --server " + address + " --app my-app --key " + key + " -- java -jar my-app.jar\n\n# the same for anything else you start:\n#   ... -- python app.py\n#   ... -- uvicorn main:app --workers 4\n#   ... -- python manage.py runserver\n#   ... -- ./start.sh"],
    docker: ["Docker, Kubernetes", "Copy the lupa-agent folder into the image and start the program through it. Inside a container this machine is not 127.0.0.1: use the server's address as the container sees it.",
      "COPY lupa-agent /lupa\nENV LUPA_SERVER=" + address + " LUPA_APP=my-app LUPA_AGENT_KEY=" + key + "\nENTRYPOINT [\"/lupa/lupa\", \"run\", \"--\", \"java\", \"-jar\", \"/app/my-app.jar\"]"],
    spring: ["Spring Boot, in the build", "If you would rather have it in the project: add the starter and two lines to application.properties. No start command changes.",
      "<dependency>\n  <groupId>dev.lupa</groupId>\n  <artifactId>lupa-spring-boot-starter</artifactId>\n  <version>0.18.0</version>\n</dependency>\n\nlupa.server=" + address + "\nlupa.key=" + key],
  };
  const other = el("section", "panelbox");
  other.appendChild(ptitle("Or start a program connected"));
  const tabs = el("div", "ways");
  for (const [id, [label]] of Object.entries(ways)) { tabs.appendChild(button("way" + (way === id ? " on" : ""), label, () => { way = id; paint(true); })); }
  other.append(tabs, el("p", "fine", ways[way][1]), copyBox(ways[way][2]));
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

function classView() {
  const page = el("div", "cls");
  page.append(classRail(), classMid());
  const probe = watchOpen();
  if (probe) { page.appendChild(runsPanel(probe)); }
  return page;
}

function classRail() {
  const rail = el("aside", "panel rail");
  rail.appendChild(ptitle("Recent classes"));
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
    legend.appendChild(el("span", null, "To watch something: click a line, or drag over several lines to take a block. A button to start the watch appears under your selection."));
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
  bar.appendChild(el("span", "meta", clock(run.time) + "  " + run.host + (run.kind === "err" ? "  " + run.what : "  " + entry(run))));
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

function chipFor(name, value, extra) {
  const chip = el("span", "chip" + (extra ? " " + extra : ""));
  chip.append(el("i", null, name + " = "), value);
  return chip;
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
  for (const line of lines) {
    const n = line.n;
    const row = el("div", "crow" + (line.skeleton ? " skel" : ""));
    const gut = el("span", "gut");
    const num = el("span", "num", n);
    // The whole line is the handle: press on it to select it, drag over others or shift-click to make a block.
    row.title = "Click to watch this line; drag or shift-click to watch a block";
    row.addEventListener("mousedown", (event) => {
      if (event.button !== 0 || event.target.closest("button")) { return; }
      event.preventDefault();
      const when = sel ? sel.when : "";
      sel = event.shiftKey && sel ? { from: Math.min(sel.from, n), to: Math.max(sel.to, n), when: when } : { from: n, to: n, anchor: n };
      dragging = !event.shiftKey;
      paint(true);
    });
    row.addEventListener("mouseenter", () => {
      if (dragging && sel) { const anchor = sel.anchor || sel.from; if (sel.from !== Math.min(anchor, n) || sel.to !== Math.max(anchor, n)) { sel = { from: Math.min(anchor, n), to: Math.max(anchor, n), anchor: anchor }; paint(true); } }
    });
    const chips = el("span", "chips");
    let under = null, underClass = "";

    if (run && run.kind === "blk") {
      const ran = run.path.includes(n);
      if (n >= pathFirst && n <= pathLast) { gut.appendChild(el("span", "path" + (n === pathFirst ? " start" : n === pathLast ? " end" : ""))); }
      if (ran) {
        row.classList.add("ran");
        const hot = run.focal && run.focal.line === n;
        gut.appendChild(el("span", "pdot" + (hot ? " big" : "")));
        for (const change of run.changes.get(n) || []) {
          if (hot && change.name === run.focal.name) { continue; }
          chips.appendChild(chipFor(change.name, change.value));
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
      const card = el("div", "vals");
      card.appendChild(el("span", "lbl", "Arriving at this line"));
      const list = [...run.frames[0].vals].filter(([name]) => name !== "this");
      if (list.length === 0) { card.appendChild(el("span", "muted", "no local variables here")); }
      for (const [name, value] of list) { card.appendChild(chipFor(name, value)); }
      under = card;
    } else if (errFrames.some((frame) => frame.line === n)) {
      const frame = errFrames.find((candidate) => candidate.line === n);
      const thrown = run.frames[0] === frame;
      row.classList.add(thrown ? "hot" : "ran");
      gut.appendChild(el("span", "pdot " + (thrown ? "err" : "big")));
      const card = el("div", "vals" + (thrown ? " err" : ""));
      card.appendChild(thrown ? el("span", "msg", run.what) : el("span", "lbl", "The error passed through here, in " + frame.where.split(":")[0]));
      for (const [name, value] of frame.vals) { if (name !== "this") { card.appendChild(chipFor(name, value, thrown ? "err" : "")); } }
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
    row.append(gut, num, text, chips);
    box.appendChild(row);
    if (under) { box.appendChild(underRow(under, underClass, run && run.kind === "blk" && n < pathLast)); }
    if (sel && n === sel.to) { box.appendChild(underRow(lineControl(), "", false)); }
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
  const panel = el("aside", "panel runs");
  const k = kind(probe);
  panel.appendChild(ptitle(k === "blk" ? "Runs through lines " + probe.line + "–" + probe.endLine : k === "err" ? "Errors caught" : "Captures", runs.length.toLocaleString()));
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
    top.append(el("span", "lbl" + (k === "err" ? " err" : ""), k === "err" ? run.what : entry(run) || "no local variables"), el("b", null, clock(run.time)));
    item.appendChild(top);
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

// ---- the drawer: instances, history, people ----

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
    const words = { "probe.create": "started watching", "probe.delete": "stopped watching", "events.read": "looked at captured values", "account.create": "added a person", "account.delete": "removed a person" };
    box.replaceChildren(dline("c-audit", ["Time", "Who", "Did what", "Details"], true));
    for (const entryRow of audit.reverse()) { box.appendChild(dline("c-audit", [el("span", "mono muted", clock(entryRow.time)), entryRow.user, words[entryRow.action] || entryRow.action, el("span", "mono muted", entryRow.detail)])); }
  } catch (failure) {
    box.replaceChildren(el("div", "empty", failure.status === 403 ? "Only people who can see every application can read the history." : "Could not load: " + failure.message));
  }
}

async function renderPeople() {
  const box = $("people");
  try {
    const people = await api("/people");
    box.replaceChildren(dline("c-people", ["Name", "Sees", "", ""], true));
    for (const person of people) {
      const remove = button("small", "Remove", async () => {
        try { await send("/people/" + encodeURIComponent(person.name), "DELETE"); } catch (failure) { $("people-result").textContent = failure.message; }
        renderPeople();
      });
      remove.disabled = person.name === me.name;
      remove.setAttribute("aria-label", "Remove " + person.name);
      box.appendChild(dline("c-people", [person.name, person.apps.length ? person.apps.join(", ") : "every application", person.write === false ? "can look, cannot change" : "", remove]));
    }
  } catch (failure) { box.replaceChildren(el("div", "empty", failure.message)); }
}

function openDrawer(tab) {
  drawerTab = tab || drawerTab;
  $("drawer").classList.remove("hidden");
  $("scrim").classList.remove("hidden");
  for (const node of document.querySelectorAll(".tab")) { node.setAttribute("aria-selected", String(node.getAttribute("data-tab") === drawerTab)); }
  for (const name of ["instances", "history", "people"]) { $("pane-" + name).classList.toggle("hidden", name !== drawerTab); }
  if (drawerTab === "instances") { renderInstances(); }
  if (drawerTab === "history") { renderHistory(); }
  if (drawerTab === "people") { renderPeople(); }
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
  $("tab-people").classList.toggle("hidden", !(me.allApplications && me.write));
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
window.addEventListener("mouseup", () => { dragging = false; });
document.addEventListener("keydown", (event) => {
  const typing = /^(INPUT|SELECT|TEXTAREA)$/.test(document.activeElement ? document.activeElement.tagName : "");
  if (event.key === "/" && !typing && me) { event.preventDefault(); ($("home-find") || $("find")).focus(); }
  if (event.key === "Escape") { closeDrawer(); if (sel) { sel = null; paint(); } }
});
document.addEventListener("click", (event) => { if (document.contains(event.target) && !event.target.closest(".finder")) { for (const node of document.querySelectorAll(".palette")) { node.classList.add("hidden"); } } });
$("health").addEventListener("click", () => openDrawer("instances"));
$("connect-app").addEventListener("click", () => { found = null; go({ name: "connect" }); });
$("open-settings").addEventListener("click", () => openDrawer());
$("close-settings").addEventListener("click", closeDrawer);
$("scrim").addEventListener("click", closeDrawer);
for (const tab of document.querySelectorAll(".tab")) { tab.addEventListener("click", () => openDrawer(tab.getAttribute("data-tab"))); }
$("add-person").addEventListener("submit", async (event) => {
  event.preventDefault();
  const body = { name: $("p-name").value.trim(), password: $("p-password").value, write: !$("p-read").checked,
    apps: $("p-apps").value.split(",").map((part) => part.trim()).filter((part) => part.length > 0) };
  try {
    await send("/people", "POST", body);
    $("people-result").textContent = "";
    for (const id of ["p-name", "p-password", "p-apps"]) { $(id).value = ""; }
    renderPeople();
  } catch (failure) { $("people-result").textContent = failure.message; }
});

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
