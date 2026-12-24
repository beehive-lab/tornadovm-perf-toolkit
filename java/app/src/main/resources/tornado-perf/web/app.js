// SPDX-License-Identifier: Apache-2.0
// TornadoVM Performance Toolkit UI. Talks to Java only through window.pywebview.api (the shim in Bridge.java).
// All untrusted text (logs, file contents, tool output) is inserted with textContent.
"use strict";

// replaceChildren() turns null/undefined into the text "null": drop empty slots and flatten lists,
// the same way el() does, so optional parts of a view can be written inline.
{
  const native = Element.prototype.replaceChildren;
  Element.prototype.replaceChildren = function (...kids) {
    return native.apply(this, kids.flat(Infinity).filter((k) => k !== null && k !== undefined && k !== false));
  };
}

const state = { view: "system", system: null, runConfig: null, pulse: null, viz: null, polling: null,
                selectedSession: null, compareSel: new Set() };
// Theme: "auto" follows the OS; "light"/"dark" are stamped on <html data-theme> and remembered.
function themeChoice() { try { return localStorage.getItem("theme") || "auto"; } catch (e) { return "auto"; } }
const theme = () => {
  const stamped = document.documentElement.dataset.theme;
  if (stamped === "light" || stamped === "dark") return stamped;
  return window.matchMedia && matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light";
};
function setTheme(choice) {
  try { localStorage.setItem("theme", choice); } catch (e) { /* ignore */ }
  if (choice === "auto") delete document.documentElement.dataset.theme;
  else document.documentElement.dataset.theme = choice;
  document.querySelectorAll("#theme-switch button").forEach((b) => b.classList.toggle("active", b.dataset.theme === choice));
  go(state.view, state.viewArg);  // charts are themed on the Java side: redraw
}
const main = () => document.getElementById("main");

// ---------- helpers ---------------------------------------------------------------------------

// A small bin (trash) icon, drawn with the text colour so it follows the theme.
function binIcon() {
  const ns = "http://www.w3.org/2000/svg";
  const svg = document.createElementNS(ns, "svg");
  for (const [k, v] of Object.entries({ viewBox: "0 0 24 24", width: "16", height: "16", fill: "none",
    stroke: "currentColor", "stroke-width": "2", "stroke-linecap": "round", "stroke-linejoin": "round", "aria-hidden": "true" })) svg.setAttribute(k, v);
  for (const d of ["M3 6h18", "M8 6V4h8v2", "M6 6l1 14h10l1-14", "M10 11v6", "M14 11v6"]) {
    const path = document.createElementNS(ns, "path"); path.setAttribute("d", d); svg.append(path);
  }
  return svg;
}

// The app's own confirmation dialog. The browser's confirm() is drawn by the operating system with
// the icon of the program running the page (java's when started from source), outside the theme.
// Resolves true (OK) or false (Cancel, Escape, a click outside). Cancel has the focus for a
// destructive action, so Enter does not delete by accident.
function askConfirm(message, { ok = "OK", danger = false } = {}) {
  return new Promise((resolve) => {
    const before = document.activeElement;
    const okBtn = el("button", { class: `btn ${danger ? "danger-solid" : "primary"}`, "data-answer": "ok" }, ok);
    const cancelBtn = el("button", { class: "btn", "data-answer": "cancel" }, "Cancel");
    const box = el("div", { class: "modal", role: "alertdialog", "aria-modal": "true", "aria-labelledby": "modal-msg" },
      el("p", { id: "modal-msg", class: "modal-msg" }, message), el("div", { class: "modal-actions" }, cancelBtn, okBtn));
    const overlay = el("div", { class: "modal-overlay" }, box);
    const finish = (answer) => {
      document.removeEventListener("keydown", onKey, true);
      overlay.remove();
      if (before && before.focus) before.focus();
      resolve(answer);
    };
    function onKey(e) {
      if (e.key === "Escape") { e.preventDefault(); finish(false); }
      else if (e.key === "Tab") {  // keep the focus inside the dialog
        e.preventDefault();
        (document.activeElement === okBtn ? cancelBtn : okBtn).focus();
      }
    }
    okBtn.addEventListener("click", () => finish(true));
    cancelBtn.addEventListener("click", () => finish(false));
    overlay.addEventListener("mousedown", (e) => { if (e.target === overlay) finish(false); });
    document.addEventListener("keydown", onKey, true);
    document.body.append(overlay);
    (danger ? cancelBtn : okBtn).focus();
  });
}

function el(tag, attrs, ...children) {
  const node = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs || {})) {
    if (v === null || v === undefined || v === false) continue;
    if (k === "class") node.className = v;
    else if (k.startsWith("on")) node.addEventListener(k.slice(2), v);
    else if (k === "html") throw new Error("raw HTML is not allowed");
    else node.setAttribute(k, v === true ? "" : v);
  }
  for (const c of children.flat()) {
    if (c === null || c === undefined || c === false) continue;
    node.append(c instanceof Node ? c : document.createTextNode(String(c)));
  }
  return node;
}
const badge = (status, text) => el("span", { class: `badge b-${status}` }, text || status.replace("_", " "));
const fmt = (v, d = 2) => (v === null || v === undefined || Number.isNaN(v) ? "–"
  : typeof v === "number" ? v.toLocaleString(undefined, { maximumFractionDigits: d }) : String(v));
const fmtNs = (ns) => (ns === null || ns === undefined ? "–" : ns >= 1e9 ? `${fmt(ns / 1e9, 3)} s`
  : ns >= 1e6 ? `${fmt(ns / 1e6, 3)} ms` : ns >= 1e3 ? `${fmt(ns / 1e3, 1)} µs` : `${fmt(ns, 0)} ns`);

function toast(message, kind = "error") {
  const t = document.getElementById("toast");
  t.textContent = message;
  t.className = `toast ${kind === "info" ? "info" : ""}`;
  clearTimeout(t._timer);
  t._timer = setTimeout(() => t.classList.add("hidden"), kind === "info" ? 3000 : 8000);
}

// Copy to the clipboard; falls back to execCommand where the window blocks the async clipboard API.
async function copyText(value, done = "Copied") {
  try { await navigator.clipboard.writeText(value); toast(done, "info"); return true; } catch (e) { /* fall back */ }
  const area = el("textarea", { style: "position:fixed;left:-9999px;top:0" });
  area.value = value; document.body.append(area); area.select();
  let ok = false; try { ok = document.execCommand("copy"); } catch (e) { ok = false; }
  area.remove();
  toast(ok ? done : "Copy is blocked here: select the text and press ⌘C / Ctrl+C.", "info");
  return ok;
}

// Re-run a session. One recorded elsewhere (imported zip, fetched from a server) carries someone
// else's command: show it and ask before running it. Returns null when the user says no.
async function rerunSession(id, overrides) {
  let r = await call("rerun", id, overrides || {});
  if (r.confirm) {
    const c = r.confirm;
    if (!(await askConfirm(`This session was recorded elsewhere (${c.origin}). Re-running it runs this on your machine:\n\n${c.text}\n\nRun it?`, { ok: "Run it" }))) return null;
    r = await call("rerun", id, overrides || {}, true);
  }
  return r;
}

async function call(name, ...args) {
  const res = await window.pywebview.api[name](...args);
  if (res && res.error) { toast(res.error); throw new Error(res.error); }
  return res;
}

function table(rows, columns, opts = {}) {
  if (!rows || !rows.length) return el("p", { class: "muted" }, opts.empty || "No data.");
  columns = columns || Object.keys(rows[0]).map((k) => ({ key: k, label: k }));
  const head = el("tr", {}, columns.map((c) => el("th", { class: c.num ? "num" : "" }, c.label)));
  const body = rows.map((r) => el("tr", { onclick: opts.onRow ? () => opts.onRow(r) : null,
                                          style: opts.onRow ? "cursor:pointer" : null },
    columns.map((c) => {
      const v = c.render ? c.render(r) : r[c.key];
      const isNum = typeof v === "number";
      return el("td", { class: c.num || isNum ? "num" : "" }, v instanceof Node ? v : isNum ? fmt(v, c.digits ?? 3) : (v ?? "–"));
    })));
  return el("div", { class: "table-wrap" }, el("table", {}, el("thead", {}, head), el("tbody", {}, body)));
}

function plot(fig, height) {
  const div = el("div", { class: "plot" });
  if (height) div.style.minHeight = `${height}px`;
  requestAnimationFrame(() => Plotly.newPlot(div, fig.data, fig.layout,
    { responsive: true, displaylogo: false, modeBarButtonsToRemove: ["sendDataToCloud"] }));
  return div;
}

function tabs(items) {
  const bar = el("div", { class: "tabs" });
  const body = el("div");
  const show = (i) => {
    [...bar.children].forEach((b, j) => b.classList.toggle("active", i === j));
    body.replaceChildren(items[i].render());
    requestAnimationFrame(() => body.querySelectorAll(".plot").forEach((p) => p.data && Plotly.Plots.resize(p)));
  };
  items.forEach((it, i) => bar.append(el("button", { onclick: () => show(i) }, it.label)));
  show(0);
  return el("div", {}, bar, body);
}

function field(label, input, help) {
  return el("label", { class: "field" }, el("span", {}, label), input, help ? el("span", { class: "small muted" }, help) : null);
}

function pathInput(value, kind, onChange) {
  const input = el("input", { type: "text", value: value || "" });
  input.addEventListener("change", () => onChange(input.value));
  const btn = el("button", { class: "btn", type: "button", onclick: async () => {
    const res = await call("choose_path", kind);
    if (res.path) { input.value = res.path; onChange(res.path); }
  } }, "Browse…");
  return el("div", { class: "with-btn" }, input, btn);
}

const splitArgs = (s) => (s.match(/"[^"]*"|'[^']*'|\S+/g) || []).map((a) => a.replace(/^["']|["']$/g, ""));
const joinArgs = (a) => (a || []).map((x) => (/\s/.test(x) ? `"${x}"` : x)).join(" ");

// ---------- navigation ------------------------------------------------------------------------

const views = { home: viewHome, app: viewApp,
                java: (a) => viewProfile({ ...(typeof a === "object" && a ? a : {}), stage: "java" }),
                tornado: (a) => viewProfile({ ...(typeof a === "object" && a ? a : {}), stage: "tornado" }),
                // "profile": the stage follows the goal (Run next, Try it) or the target kind
                profile: (a) => viewProfile({ ...(a || {}), stage: a && (a.goal === "java" || a.kind === "jvm") ? "java" : "tornado" }), system: viewSystem, sessions: viewSessions, compare: viewCompare,
                sweeps: viewSweeps, pulse: viewPulse, viz: viewViz, settings: viewSettings,
                // earlier page names (links, "Try it"): the matching part of New profile
                start: viewHome,
                run: (a) => viewProfile(typeof a === "string" ? { kind: "code", watch: a } : { ...(a || {}), kind: "code" }),
                trace: (a) => viewProfile(typeof a === "string" ? { kind: "app", watch: a } : { ...(a || {}), kind: "app" }),
                attach: () => viewProfile({ kind: "jvm", stage: "java" }) };

function go(view, arg) {
  state.view = view;
  state.viewArg = arg;
  const navView = { start: "home", app: "tornado", run: "tornado", trace: "tornado", attach: "java",
                    profile: arg && (arg.goal === "java" || arg.kind === "jvm") ? "java" : "tornado" }[view] || view;
  document.querySelectorAll("#nav button").forEach((b) => b.classList.toggle("active", b.dataset.view === navView));
  if (state.polling) { clearInterval(state.polling); state.polling = null; }
  main().replaceChildren(el("div", { class: "loading" }, "Loading…"));
  Promise.resolve(views[view](arg)).catch((e) => {
    main().replaceChildren(el("div", { class: "empty" }, `Could not load this view: ${e.message}`));
  });
}

async function system(refresh = false) {
  if (!state.system || refresh) state.system = await call("get_system", refresh);
  return state.system;
}

// ---------- Home ------------------------------------------------------------------------------

const KINDS = [
  { id: "code", name: "Java code", line: "A project, classes or a JAR. The toolkit launches it on the devices you choose.",
    example: "e.g. the MatMul example, your Maven project" },
  { id: "app", name: "An application", line: "Your own start command: scripts, servers, Maven/Gradle, tests, IDE or container runs.",
    example: "e.g. an LLM server, ./start.sh, mvn test" },
  { id: "jvm", name: "A running JVM", line: "Already running and should not be restarted. Java side only (JFR, async-profiler).",
    example: "e.g. a server in production-like use" },
];
// Stored times are UTC (ISO 8601); show them in local time as "YYYY-MM-DD HH:MM:SS".
const fmtDate = (iso) => {
  if (!iso) return "";
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return String(iso).replace("T", " ").slice(0, 19);
  const p = (n) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
};

async function viewHome() {
  const sys = await system();
  const res = await call("list_sessions");
  const recent = res.sessions.filter((x) => !x.parent).slice(0, 6);
  const apps = (await call("list_apps")).apps;
  const tv = sys.environment.tornado;
  const vendor = sys.tools.filter((c) => c.layer === "device" && (c.state === "ready" || c.state === "partial")).map((c) => c.name);
  const openSample = async (view) => { const ex = await call("examples");
    if (view === "pulse") { state.pulse = { path: ex.profile }; go("pulse"); } else { state.viz = { path: ex.bytecodes }; go("viz"); } };
  const card = (k) => el("div", { class: "card kind-card", role: "button", tabindex: "0", onclick: () => go("profile", { kind: k.id }),
    onkeydown: (e) => { if (e.key === "Enter") go("profile", { kind: k.id }); } },
    el("h3", {}, k.name), el("p", {}, k.line), el("p", { class: "small muted" }, k.example),
    el("span", { class: "kind-go" }, "Profile →"));
  const appCard = (a) => el("div", { class: "card kind-card app-card", role: "button", tabindex: "0",
    onclick: () => go("app", a.id), onkeydown: (e) => { if (e.key === "Enter") go("app", a.id); } },
    el("h3", {}, a.name), el("p", {}, a.description),
    el("p", { class: "small muted" }, a.problems.length ? "Needs setup: " + a.problems[0]
      : `${a.recordings} recording(s)${a.last ? " · last " + fmtDate(a.last) : ""}`),
    el("span", { class: "kind-go" }, a.problems.length ? "Set up →" : "Record →"));
  const stageCard = (stage, points, extra) => el("div", { class: "card stage-card", role: "button", tabindex: "0",
    onclick: () => go(stage), onkeydown: (e) => { if (e.key === "Enter") go(stage); } },
    el("h3", {}, el("span", { class: "stage-n" }, STAGES[stage].n), STAGES[stage].title),
    el("ul", { class: "small" }, points.map((t) => el("li", {}, t))), extra,
    el("span", { class: "kind-go" }, "Start →"));
  main().replaceChildren(
    el("h1", {}, "Profile, accelerate, profile again"),
    el("p", { class: "sub" }, "Find the Java code worth accelerating, port it to TornadoVM, then measure and tune the accelerated version."),
    el("div", { class: "grid stages" },
      stageCard("java", ["Your plain Java application, a start command or a running JVM",
        "JFR and async-profiler: flame graph, hot methods of your code, GC, threads",
        "Result: the methods worth porting to TornadoVM (and a prompt for TornadoInsight)"]),
      stageCard("tornado", ["My apps (jitLLM, ...), your TornadoVM program or its start command",
        "TornadoVM profiler → TornadoPulse · bytecodes → TornadoViz",
        "Devices, input sizes, vendor profilers for kernels and native libraries"],
        apps.length ? el("p", { class: "small muted" }, "My apps: ", apps.map((a) => a.name).join(", ")) : null)),
    el("div", { class: "card recording-row" },
      el("div", {}, el("strong", {}, "Already have a recording?"), el("span", { class: "small muted" },
        " TornadoVM profiler or bytecode logs, JFR, Nsight, JMH, session archives (also File → Open recording…)")),
      el("div", { class: "row" },
        el("button", { class: "btn", onclick: async () => { const p = await call("choose_path", "file");
          if (p.path) { const r = await call("import_into_session", p.path); go("sessions", r.session); } } }, "Open recording…"),
        el("button", { class: "btn", onclick: () => openSample("pulse") }, "Sample profile"),
        el("button", { class: "btn", onclick: () => openSample("viz") }, "Sample bytecodes"))),
    el("h2", {}, "Recent sessions"),
    recent.length ? table(recent, [{ key: "name", label: "Session" }, { key: "kind", label: "Kind" },
      { key: "status", label: "Status", render: (x) => badge(x.status) }, { key: "created", label: "Created", render: (x) => fmtDate(x.created) }],
      { onRow: (x) => go(x.kind === "comparison" ? "compare" : x.kind === "sweep" ? "sweeps" : "sessions", x.id) })
      : el("p", { class: "muted" }, "Nothing recorded yet."),
    el("details", { class: "card", style: "margin-top:16px" },
      el("summary", {}, el("strong", {}, "How it works"), el("span", { class: "small muted" }, " — the everyday loop and this machine")),
      el("ol", { class: "steps", style: "margin-top:12px" },
        el("li", {}, el("div", {}, el("h3", {}, "Java profiling"), el("p", { class: "muted" },
          "Profile the plain Java version: the hot methods of your code are the candidates (“Candidate for TornadoVM” finding)."))),
        el("li", {}, el("div", {}, el("h3", {}, "Port, then TornadoVM profiling"), el("p", { class: "muted" },
          "Quick check, then follow the findings: where does the time go · which device · from which input size · why is this kernel slow."))),
        el("li", {}, el("div", {}, el("h3", {}, "Change the code, re-run, compare"), el("p", { class: "muted" },
          "Pin a good run as the baseline; every later run shows what changed against it. “Copy for TornadoInsight” hands a finding to its LLM-assisted code transformation.")))),
      el("dl", { class: "kv", style: "margin-top:12px" },
        el("dt", {}, "TornadoVM"), el("dd", {}, tv.found ? `${tv.version || "found"} · ${tv.targets.length} device(s): ${tv.backends.join(", ")}` : "not found (Java code needs it; applications can bring their own)"),
        el("dt", {}, "Vendor profilers"), el("dd", {}, vendor.length ? vendor.join(", ") : "none detected (optional)"))));
}

// ---------- System ----------------------------------------------------------------------------

// ---------- An app: settings, depth, Record ------------------------------------------------------

async function viewApp(appId) {
  const apps = (await call("list_apps")).apps;
  const a = apps.find((x) => x.id === appId);
  if (!a) { main().replaceChildren(el("div", { class: "empty" }, "Unknown app.")); return; }
  const values = { ...a.values };
  const depth = { id: loadJSON(`appDepth:${a.id}`, a.depths[0].id) };
  const status = el("div");
  const problems = el("div");
  const showProblems = (list) => problems.replaceChildren(list.length ? el("div", { class: "hint warn" }, list.join(" ")) : "");
  showProblems(a.problems);
  const input = (st) => {
    if (st.kind === "folder") return pathInput(values[st.id] || "", "folder", (v) => { values[st.id] = v; });
    if (st.kind === "file") {
      const opts = [...new Set([...(a.choices[st.id] || []), ...(values[st.id] ? [values[st.id]] : [])])];
      const sel = el("select", {}, opts.length ? opts.map((f) => el("option", { value: f, selected: f === values[st.id] },
        f.split("/").pop() + "  —  " + f)) : el("option", { value: "" }, "(none found)"));
      sel.addEventListener("change", () => { values[st.id] = sel.value; });
      return el("div", { class: "with-btn" }, sel, el("button", { class: "btn", onclick: async () => {
        const r = await call("choose_path", "file"); if (r.path) { values[st.id] = r.path; sel.prepend(el("option", { value: r.path, selected: true }, r.path)); sel.value = r.path; } } }, "Other…"));
    }
    const i = el(st.id === "prompt" ? "textarea" : "input", st.id === "prompt" ? {} : { type: "text", inputmode: st.kind === "int" ? "numeric" : null });
    i.value = values[st.id] || ""; i.addEventListener("input", () => { values[st.id] = i.value; });
    return i;
  };
  const depthBox = el("div");
  const renderDepths = () => depthBox.replaceChildren(el("div", { class: "goal-grid" }, a.depths.map((d) => el("button", {
    class: `goal ${d.id === depth.id ? "active" : ""}`, onclick: () => { depth.id = d.id; saveJSON(`appDepth:${a.id}`, d.id); renderDepths(); } },
    el("strong", {}, d.name), el("span", { class: "small" }, d.description)))));
  renderDepths();
  const recordBtn = el("button", { class: "btn primary", onclick: async () => {
    recordBtn.disabled = true;
    try {
      await call("save_app_values", a.id, values);
      const r = await call("record_app", a.id, depth.id, values);
      showProblems([]);
      watchRun(r.session, status);
      status.scrollIntoView({ behavior: "smooth" });
    } catch (e) { showProblems([e.message]); } finally { recordBtn.disabled = false; }
  } }, "Record");
  const res = await call("list_sessions");
  const mine = res.sessions.filter((x) => x.project === `app:${a.id}` && !x.parent);
  main().replaceChildren(
    el("div", { class: "row", style: "justify-content:space-between" },
      el("div", {}, el("h1", {}, a.name), el("p", { class: "sub" }, a.description)),
      a.repository ? el("span", { class: "small muted mono" }, a.repository) : null),
    problems,
    el("div", { class: "split" },
      el("div", { class: "card" }, el("h3", {}, "Settings"),
        a.settings.map((st) => field(st.label, input(st), st.help || null)),
        el("p", { class: "small muted" }, "Remembered for the next recording.")),
      el("div", {},
        el("div", { class: "card" }, el("h3", {}, "Record"), depthBox,
          el("div", { class: "row", style: "margin-top:12px" }, recordBtn,
            el("span", { class: "small muted" }, "Starts the app, records it, and opens what happened inside.")),
          status))),
    el("h2", {}, "Recordings"),
    mine.length ? table(mine, [{ key: "name", label: "Recording" },
      { key: "status", label: "Status", render: (x) => el("span", {}, badge(x.status), x.is_baseline ? el("span", { class: "badge b-ready baseline-mark" }, "baseline") : "") },
      { key: "target", label: "Device" }, { key: "created", label: "When", render: (x) => fmtDate(x.created) }],
      { onRow: (x) => go("sessions", x.id) }) : el("p", { class: "muted" }, "No recordings yet."));
}

function renderInside(data, sessionId) {
  const app = data.app || {};
  const steps = app.steps || {};
  const unit = steps.unit || "step";
  const ms = (ns) => (ns === undefined || ns === null ? "–" : fmtNs(ns));
  const metrics = (app.metrics || {}).rows || [];
  return el("div", {},
    metrics.length ? el("div", {}, el("h3", {}, `${app.name || "App"}'s own numbers`),
      el("div", { class: "grid", style: "grid-template-columns:repeat(auto-fill,minmax(170px,1fr))" }, metrics.map((m) =>
        el("div", { class: "card tight" }, el("div", { class: "small muted" }, m.metric),
          el("div", { style: "font-size:20px;font-weight:600" }, `${fmt(m.value, m.unit === "ms" ? 0 : 2)} ${m.unit}`),
          m.detail ? el("div", { class: "small muted" }, m.detail) : null))),
      (app.metrics || {}).execution_path ? el("p", { class: "small muted" }, `Execution path: ${app.metrics.execution_path}`) : null)
      : el("p", { class: "small muted" }, "The app wrote no metrics of its own in this recording."),
    (app.notes || []).length ? el("div", { class: "hint warn" }, app.notes.join(" ")) : null,
    (steps.phases || []).length ? el("div", {},
      el("h3", { style: "margin-top:16px" }, "Phases (TornadoVM device time)"),
      el("p", { class: "small muted" }, `A ${unit} is one pass over the task graphs. The first ${unit} includes compiling the kernels; median and p90 leave it out.`),
      table(steps.phases.map((p) => ({ ...p })), [{ key: "phase", label: "Phase" }, { key: "steps", label: `${unit}s`, num: true },
        { key: "first_ns", label: "First", render: (p) => ms(p.first_ns) }, { key: "median_ns", label: "Median", render: (p) => ms(p.median_ns) },
        { key: "p90_ns", label: "p90", render: (p) => ms(p.p90_ns) }, { key: "total_ns", label: "Total", render: (p) => ms(p.total_ns) },
        { key: "kernel_ns", label: "Kernels", render: (p) => ms(p.kernel_ns) }, { key: "copy_ns", label: "Transfers", render: (p) => ms(p.copy_ns) },
        { key: "compile_ns", label: "Compilation", render: (p) => ms(p.compile_ns) }]),
      data.figures.steps ? plot(data.figures.steps, 380) : null,
      steps.step_count > (steps.steps || []).length ? el("p", { class: "small muted" }, `Chart shows the first ${steps.steps.length} of ${steps.step_count} ${unit}s.`) : null,
      el("h3", { style: "margin-top:16px" }, "Task graphs"),
      table(steps.graphs, [{ key: "graph", label: "Task graph" }, { key: "instances", label: "Graphs", num: true },
        { key: "executions", label: "Runs", num: true }, { key: "share", label: "Share", render: (g) => `${fmt(100 * g.share, 1)} %` },
        { key: "time_ns", label: "Total", render: (g) => ms(g.time_ns) }, { key: "avg_ns", label: "Per run", render: (g) => ms(g.avg_ns) },
        { key: "kernel_ns", label: "Kernels", render: (g) => ms(g.kernel_ns) }, { key: "copy_in_ns", label: "Copy-in", render: (g) => ms(g.copy_in_ns) },
        { key: "dispatch_ns", label: "Dispatch", render: (g) => ms(g.dispatch_ns) }]))
      : el("p", { class: "muted" }, "No TornadoVM profiler data in this recording (Java side only, or the app ran no task graphs)."),
    el("div", { class: "row", style: "margin-top:14px" },
      data.session.has_profile ? el("button", { class: "btn", onclick: () => go("pulse", { session: sessionId }) }, "Open in TornadoPulse") : null,
      data.session.has_bytecodes ? el("button", { class: "btn primary", onclick: () => go("viz", { session: sessionId }) }, "Open in TornadoViz")
        : el("span", { class: "small muted" }, "Record at depth “Detailed” to see every allocation, transfer and launch in TornadoViz.")));
}

async function viewSystem(refresh) {
  const sys = await system(refresh === true);
  const env = sys.environment, hw = env.hardware, tv = env.tornado, jdk = env.jdk;
  const layers = { tornadovm: "TornadoVM layer", jvm: "JVM / Java layer", device: "Device layer (vendor profilers)" };
  const toolCard = (c) => el("div", { class: "card" },
    el("div", { class: "row", style: "justify-content:space-between" }, el("h3", {}, c.name), badge(c.state)),
    c.status.version ? el("div", { class: "small muted" }, `version ${c.status.version}`) : null,
    el("p", { class: "small" }, c.summary),
    c.status.notes.length ? el("ul", { class: "small muted" }, c.status.notes.map((n) => el("li", {}, n))) : null,
    c.state === "not_installed" ? el("div", { class: "small" },
      el("ol", {}, (c.install.steps || []).map((s) => el("li", {}, s))),
      c.install.url ? el("button", { class: "btn", onclick: () => call("open_path", c.install.url) }, "Installation guide") : null)
      : null,
    el("details", {}, el("summary", { class: "small" }, "Support per device"),
      el("table", {}, el("tbody", {}, c.targets.map((t) => el("tr", {},
        el("td", { class: "small" }, t.label), el("td", {}, badge(t.support.status)),
        el("td", { class: "small muted" }, t.support.reason || t.support.captures,
           t.support.verified ? "" : " (unverified)")))))));

  main().replaceChildren(
    el("div", { class: "row", style: "justify-content:space-between" },
      el("div", {}, el("h1", {}, "System"),
        el("p", { class: "sub" }, "Detected hardware, TornadoVM backends and devices, and which profilers can be used with them.")),
      el("button", { class: "btn", onclick: () => go("system", true) }, "Re-scan")),
    el("div", { class: "grid" },
      el("div", { class: "card" }, el("h3", {}, "Machine"), el("dl", { class: "kv" },
        el("dt", {}, "OS"), el("dd", {}, `${hw.os} ${hw.os_release} (${hw.arch})`),
        el("dt", {}, "CPU"), el("dd", {}, hw.cpu_model),
        el("dt", {}, "Cores"), el("dd", {}, `${hw.cores_physical ?? "?"} physical / ${hw.cores_logical} logical`
          + (hw.numa_nodes ? ` · ${hw.numa_nodes} NUMA node(s)` : "")),
        el("dt", {}, "GPUs"), el("dd", {}, hw.gpus.length ? hw.gpus.map((g) => `${g.name} [${g.vendor}]`).join("; ") : "none detected"))),
      el("div", { class: "card" }, el("h3", {}, "TornadoVM"), tv.found ? el("dl", { class: "kv" },
        el("dt", {}, "Version"), el("dd", {}, tv.version || "unknown"),
        el("dt", {}, "SDK"), el("dd", { class: "mono" }, tv.sdk),
        el("dt", {}, "Backends"), el("dd", {}, tv.backends.join(", ") || "none")) : el("p", {}, tv.errors.join(" ")),
        tv.found && tv.errors.length ? el("p", { class: "small muted" }, tv.errors.join(" ")) : null,
        !tv.found ? el("button", { class: "btn", onclick: () => go("settings") }, "Set TornadoVM SDK") : null),
      el("div", { class: "card" }, el("h3", {}, "Java"), jdk.found ? el("dl", { class: "kv" },
        el("dt", {}, "JDK"), el("dd", {}, `${jdk.vendor} ${jdk.version}`),
        el("dt", {}, "Home"), el("dd", { class: "mono" }, jdk.home),
        el("dt", {}, "JFR"), el("dd", {}, jdk.supports_jfr ? "available" : "not available")) : el("p", {}, "No JDK found. Set JAVA_HOME or choose it in Settings."))),
    el("h2", {}, "Execution targets"),
    table(env.targets, [
      { key: "key", label: "Key", render: (t) => el("span", { class: "mono" }, t.key) },
      { key: "label", label: "Device" },
      { key: "backend", label: "Backend" }, { key: "vendor", label: "Vendor" },
      { key: "device_type", label: "Type" }, { key: "runtime", label: "Runtime" },
      { key: "is_default", label: "Default", render: (t) => (t.is_default ? "yes" : "") }]),
    ...Object.entries(layers).map(([layer, title]) => el("div", {}, el("h2", {}, title),
      el("div", { class: "grid" }, sys.tools.filter((c) => c.layer === layer).map(toolCard)))));
}

// ---------- New profile: target → where → goal → details --------------------------------------

function defaultRunConfig() {
  return { name: "my-app", mode: "classpath", java_file: "", classpath: "", main_class: "", jar: "", module: "", command: "",
           app_args: [], args_style: "params", jvm_options: [], device_tasks: [], baseline_args: [],
           working_dir: "", env: {}, timeout_s: 3600, combine_passes: false, tool_options: {},
           repetitions: 1, warmup_runs: 0, project: "", launcher: "tornado", jmh_args: [] };
}
function defaultTrace() {
  return { name: "my-trace", command: "", shell: false, working_dir: "", sources: ["tornado-profiler", "jfr"], ready: "none",
           ready_value: "", ready_timeout_s: 300, workload: "", stop: "exit", stop_after_s: 60, timeout_s: 3600 };
}
const TRACE_SOURCES = [
  ["tornado-profiler", "TornadoVM profiler", "Kernel, transfer and dispatch times per task (TornadoPulse)."],
  ["tornado-bytecodes", "TornadoVM bytecode log", "Allocations, transfers and launches (TornadoViz). Short runs only."],
  ["tornado-kernels", "Generated kernels", "The device code TornadoVM generates; used to spot double precision."],
  ["jfr", "JDK Flight Recorder", "Java side: hot methods, GC, JIT, threads waiting for the GPU driver."],
];
const TRACE_PRESETS = {
  program: { label: "Program", fill: { command: "tornado -cp app.jar com.example.Main 1024", ready: "none", workload: "", stop: "exit" },
             hint: "Runs until the program exits." },
  server: { label: "Server + workload", fill: { command: "./start-server.sh --port 8080", ready: "url", ready_value: "http://127.0.0.1:8080/",
             workload: 'for i in 1 2 3 4 5; do curl -s http://127.0.0.1:8080/ > /dev/null; done', stop: "after-workload" },
             hint: "Waits until the server answers, runs the workload, then stops the server cleanly." },
  build: { label: "Maven / Gradle", fill: { command: "mvn -q exec:java -Dexec.mainClass=com.example.Main", ready: "none", workload: "", stop: "exit" },
           hint: "The settings reach the JVM the build tool starts." },
  tests: { label: "Tests", fill: { command: "mvn -q test -Dtest=MyTornadoTest", ready: "none", workload: "", stop: "exit" },
           hint: "Profiles TornadoVM code under your tests (forked test JVMs included)." },
};
const fmtClock = (ms) => { const s = Math.max(0, Math.floor(ms / 1000));
  return `${String(Math.floor(s / 60)).padStart(2, "0")}:${String(s % 60).padStart(2, "0")}`; };
const loadJSON = (key, fallback) => { try { return JSON.parse(localStorage.getItem(key)) || fallback; } catch (e) { return fallback; } };
const saveJSON = (key, value) => { try { localStorage.setItem(key, JSON.stringify(value)); } catch (e) { /* ignore */ } };

function segmented(options, value, onChange) {
  return el("div", { class: "segmented", role: "group" }, options.map(([v, label, title]) =>
    el("button", { class: v === value ? "active" : "", title: title || null, onclick: () => onChange(v) }, label)));
}

function copyCommandBlock(getCommand) {
  const out = el("div");
  const btn = el("button", { class: "btn", title: "The same profile as a tornado-perf command: for a terminal, scripts, CI or an IDE plugin",
    onclick: async () => {
      const r = await getCommand();
      out.replaceChildren(el("pre", { class: "mono command" }, r.command));
      copyText(r.command, "Command copied");
      // the command is always shown below the button, also when the window blocks the clipboard
    } }, "Copy as command");
  return { btn, out };
}

// The development cycle: 1. Java profiling (find what to accelerate), 2. TornadoVM profiling.
const STAGES = {
  java: { n: "1", title: "Java profiling",
    lines: { code: "A project, classes or a JAR, run with plain java (no TornadoVM).",
             app: "Your own start command (scripts, servers, Maven/Gradle, tests): JFR is added to every JVM it starts.",
             jvm: "Already running and should not be restarted: JFR (and async-profiler) attach to it." },
    sub: "Profile your plain Java application with JFR and async-profiler. The flame graph and the hot methods of your code show what is worth accelerating with TornadoVM. No TornadoVM needed.",
    kinds: ["code", "app", "jvm"], goal: "java" },
  tornado: { n: "2", title: "TornadoVM profiling",
    sub: "Profile the accelerated application: TornadoVM's profiler (TornadoPulse), its bytecodes (TornadoViz), device comparisons, input sizes, and the vendor profilers for kernels and native libraries.",
    kinds: ["code", "app"], goal: "quick" },
};

async function viewProfile(arg) {
  const sys = await system();
  const opts = arg && typeof arg === "object" ? arg : {};
  const stage = opts.stage === "java" ? "java" : "tornado";
  const S = STAGES[stage];
  if (state.lastStage !== stage) { state.runConfig = null; state.lastStage = stage; }
  state.profiles = state.profiles || {};
  const p = state.profiles[stage] || (state.profiles[stage] = { kind: loadJSON(`profileKind:${stage}`, "code"), goal: S.goal, host: "" });
  let from = null;
  if (opts.from) {
    from = (await call("get_session", opts.from, theme())).session;
    p.kind = from.kind === "trace" ? "app" : from.kind === "attach" ? "jvm" : "code";
  }
  if (opts.kind) p.kind = opts.kind;
  if (!S.kinds.includes(p.kind)) p.kind = "code";
  if (opts.goal) p.goal = opts.goal;
  const goals = (await call("get_goals")).goals;
  const hosts = ((await call("get_settings")).settings.remote_hosts) || [];
  const apps = stage === "tornado" ? (await call("list_apps")).apps : [];
  const status = el("div");
  const header = el("div");
  const details = el("div");
  const ctx = { sys, status, from, opts, stage, get goal() { return p.goal; }, get host() { return p.host; },
                get goalInfo() { return goals.find((g) => g.id === p.goal); } };

  const render = () => {
    saveJSON(`profileKind:${stage}`, p.kind);
    const available = goals.filter((g) => g.targets.includes(p.kind) && (stage === "java" ? g.id === "java" : g.id !== "java"));
    if (!available.some((g) => g.id === p.goal && g.available !== false)) p.goal = S.goal;
    if (p.kind === "jvm") p.host = "";
    const where = p.kind === "jvm" ? el("span", { class: "small muted" }, "This machine (attach works locally)")
      : segmented([["", "This machine"], ...hosts.map((h) => [h, `GPU server · ${h}`])], p.host, (v) => { p.host = v; render(); });
    const asyncProf = sys.tools.find((c) => c.id === "async-profiler");
    const third = stage === "java"
      ? el("div", { class: "step" }, el("span", { class: "step-n" }, "3"), el("div", {}, el("h3", {}, "Records"),
          el("ul", { class: "small", style: "margin:0;padding-left:18px" },
            el("li", {}, "JDK Flight Recorder: hot methods of your code, GC, JIT, threads"),
            el("li", {}, "async-profiler: flame graph ", asyncProf && asyncProf.state !== "not_installed"
              ? badge("ready") : el("span", { class: "muted" }, "(not installed: JFR only; see Setup → System)")))))
      : el("div", { class: "step" }, el("span", { class: "step-n" }, "3"), el("div", {}, el("h3", {}, "Goal"),
          el("div", { class: "goal-grid" }, available.filter((g) => g.available !== false).map((g) => el("button", {
            class: `goal ${g.id === p.goal ? "active" : ""}`, title: g.note || null,
            onclick: () => { p.goal = g.id; render(); } },
            el("strong", {}, g.name), el("span", { class: "small" }, g.question)))),
          el("p", { class: "small muted" }, ctx.goalInfo.description),
          ctx.goalInfo.note ? el("p", { class: "small", style: "margin-top:-4px" }, ctx.goalInfo.note) : null,
          // hidden goals: one line, so it is clear what exists elsewhere and why not here
          available.some((g) => g.available === false) ? el("p", { class: "small muted goal-hidden" }, "Not on this machine: ",
            available.filter((g) => g.available === false).map((g) => `${g.name} (${g.note.replace(/\.$/, "")})`).join("; "), ".") : null));
    header.replaceChildren(
      el("div", { class: "step" }, el("span", { class: "step-n" }, "1"), el("div", {}, el("h3", {}, "What"),
        segmented(KINDS.filter((k) => S.kinds.includes(k.id)).map((k) => [k.id, k.name, k.line]), p.kind, (v) => { p.kind = v; render(); }),
        el("p", { class: "small muted" }, (S.lines && S.lines[p.kind]) || KINDS.find((k) => k.id === p.kind).line))),
      el("div", { class: "step" }, el("span", { class: "step-n" }, "2"), el("div", {}, el("h3", {}, "Where"), where,
        p.kind !== "jvm" && !hosts.length ? el("p", { class: "small muted" }, "Add GPU servers (SSH) in Settings to run there and analyze here.") : null)),
      third);
    const builder = { code: buildCode, app: buildApp, jvm: buildJvm }[p.kind];
    builder(details, ctx);
  };
  main().replaceChildren(
    el("div", { class: "row", style: "justify-content:space-between" },
      el("h1", {}, el("span", { class: "stage-n" }, S.n), S.title),
      el("button", { class: "btn", onclick: () => go(stage === "java" ? "tornado" : "java") },
        stage === "java" ? "Next: 2 · TornadoVM profiling →" : "← 1 · Java profiling")),
    el("p", { class: "sub" }, S.sub),
    apps.length ? el("div", {}, el("h2", { style: "margin-top:4px" }, "My apps"),
      el("div", { class: "grid kinds" }, apps.map((a) => el("div", { class: "card kind-card app-card", role: "button", tabindex: "0",
        onclick: () => go("app", a.id), onkeydown: (e) => { if (e.key === "Enter") go("app", a.id); } },
        el("h3", {}, a.name), el("p", { class: "small" }, a.description),
        el("span", { class: "kind-go" }, a.problems.length ? "Set up →" : "Record →")))),
      el("h2", {}, "Your TornadoVM program")) : null,
    header, el("div", { class: "step" }, el("span", { class: "step-n" }, "4"), el("div", { style: "flex:1;min-width:0" },
      el("h3", {}, "Details"), details)),
    el("h2", {}, "Progress"), status);
  render();
  if (opts.watch) watchRun(opts.watch, status);
}

async function startProfile(ctx, kind, payload, startLocal) {
  // Runs locally, or on a GPU server through `tornado-perf remote` (the same command "Copy as command" shows).
  if (ctx.host) {
    const cmd = await call("profile_command", kind, { ...payload, host: ctx.host });
    const r = await call("start_remote", ctx.host, cmd.args);
    return watchJob(r.job, ctx.status, ctx.host);
  }
  const r = await startLocal();
  watchRun(r.session, ctx.status);
}

// ---- Java code (launched by the toolkit) ----

async function buildCode(root, ctx) {
  const { sys, opts, from } = ctx;
  const goal = ctx.goalInfo;
  const projects = (await call("list_projects")).projects;
  if (opts.project !== undefined) state.projectId = opts.project;
  if (from) state.projectId = from.project && projects.some((x) => x.id === from.project) ? from.project : "";
  if (state.projectId === undefined) { try { state.projectId = localStorage.getItem("projectId") || ""; } catch (e) { state.projectId = ""; } }
  const project = projects.find((x) => x.id === state.projectId) || null;
  if (!project) state.projectId = "";
  if (from) state.runConfig = { ...defaultRunConfig(), ...from.config, project: state.projectId };
  else if (project) state.runConfig = { ...defaultRunConfig(), ...project.config, project: project.id };
  else if (!state.runConfig || state.runConfig.project) state.runConfig = { ...defaultRunConfig(), ...loadJSON(`runConfig:${ctx.stage}`, {}), project: "" };
  const cfg = state.runConfig;
  const javaStage = ctx.stage === "java";
  if (javaStage) cfg.launcher = "plain";  // plain java, no TornadoVM
  else if (cfg.launcher === "plain") cfg.launcher = "tornado";
  delete cfg.sweep;
  const save = () => { saveJSON(`runConfig:${ctx.stage}`, cfg); try { localStorage.setItem("projectId", state.projectId); } catch (e) { /* ignore */ } };
  const rerender = () => buildCode(root, { ...ctx, opts: {}, from: null, goalInfo: ctx.goalInfo, host: ctx.host, goal: ctx.goal,
                                           sys, status: ctx.status });
  const text = (key, ph) => { const i = el("input", { type: "text", value: cfg[key] || "", placeholder: ph || "" });
    i.addEventListener("input", () => { cfg[key] = i.value; save(); }); return i; };
  const list = (key, ph) => { const i = el("input", { type: "text", value: joinArgs(cfg[key]), placeholder: ph || "" });
    i.addEventListener("input", () => { cfg[key] = splitArgs(i.value); save(); }); return i; };
  const num = (key, min) => { const i = el("input", { type: "text", inputmode: "numeric", value: String(cfg[key] ?? min) });
    i.addEventListener("input", () => { const v = parseInt(i.value, 10); cfg[key] = Number.isFinite(v) && v >= min ? v : min; save(); }); return i; };

  // project
  const pick = el("select", {}, el("option", { value: "" }, "— no project (describe the app below) —"),
    projects.map((x) => el("option", { value: x.id, selected: x.id === state.projectId }, `${x.name} (${x.source})`)));
  pick.addEventListener("change", () => { state.projectId = pick.value; state.runConfig = null; save(); rerender(); });
  const createFrom = async (kind) => {
    const r0 = await call("choose_path", kind);
    if (!r0.path) return;
    toast("Reading the project (Maven/Gradle may take a moment)…", "info");
    const r = await call("create_project", r0.path);
    state.projectId = r.project.id; state.runConfig = null; rerender();
  };
  void createFrom;
  const savedRow = el("div", { class: "with-btn" }, pick,
    project ? el("button", { class: "btn", onclick: () => go("sessions", { project: project.id }) }, "History") : null,
    project ? el("button", { class: "btn danger", onclick: async () => { if (await askConfirm("Delete this project? Its sessions are kept.", { ok: "Delete", danger: true })) {
      await call("delete_project", project.id); state.projectId = ""; state.runConfig = null; rerender(); } } }, "Delete") : null);

  // Program: the one required field. A .java/.class file, a JAR, or a folder (Maven/Gradle project
  // or compiled classes); the toolkit works out the rest.
  const programValue = () => (project ? project.folder || project.name : cfg.mode === "file" ? cfg.java_file
    : cfg.mode === "jar" || cfg.mode === "jmh" ? cfg.jar : cfg.mode === "classpath" ? cfg.classpath
      : cfg.mode === "module" ? cfg.module : cfg.command) || "";
  const useProgram = async (path) => {
    path = (path || "").trim();
    if (!path) return;
    const base = path.split(/[\\/]/).pop();
    if (/\.(java|class)$/i.test(path)) {
      state.projectId = "";
      Object.assign(cfg, { mode: "file", java_file: path, project: "", name: base.replace(/\.(java|class)$/i, "") });
    } else {
      toast("Reading it (a Maven/Gradle project may take a moment)…", "info");
      try {
        const r = await call("create_project", path);
        state.projectId = r.project.id; state.runConfig = null;
      } catch (e) { return; }
    }
    save(); rerender();
  };
  const programInput = el("input", { type: "text", value: programValue(),
    placeholder: "a .java or .class file, a JAR, or a Maven/Gradle project folder" });
  programInput.addEventListener("change", () => useProgram(programInput.value));
  const programRow = el("div", { class: "with-btn" }, programInput,
    el("button", { class: "btn", title: "A .java or .class file, or a JAR", onclick: async () => {
      const r = await call("choose_path", "file"); if (r.path) useProgram(r.path); } }, "File…"),
    el("button", { class: "btn", title: "A Maven/Gradle project, or a folder of compiled classes", onclick: async () => {
      const r = await call("choose_path", "folder"); if (r.path) useProgram(r.path); } }, "Folder…"),
    javaStage ? null : el("button", { class: "btn", title: "TornadoVM's matrix multiplication, ready to run", onclick: async () => {
      const r = await call("create_example_project"); state.projectId = r.project.id; state.runConfig = null; rerender(); } }, "MatMul example"));
  const what = project ? `${project.source[0].toUpperCase()}${project.source.slice(1)} project${project.folder ? " · " + project.folder : ""}`
    : cfg.mode === "file" && /\.java$/i.test(cfg.java_file) ? "Java source: compiled for you, with the other .java files of its folder (the package is handled)."
    : cfg.mode === "file" ? "Compiled class: its classpath root is found from its package."
    : cfg.mode === "jar" && cfg.jar ? "JAR: started with java -jar (main class from its manifest)."
    : cfg.mode === "jmh" ? "JMH benchmarks (see Advanced)."
    : cfg.mode === "module" || cfg.mode === "command" ? `Launch mode ${cfg.mode} (see Advanced).`
    : cfg.classpath ? "Compiled classes on a classpath: give the main class." : "Choose what to run.";
  const programHelp = el("div", { class: "small muted", style: "margin:-4px 0 8px" }, what,
    project && project.notes.length ? el("ul", {}, project.notes.map((n) => el("li", {}, n))) : null);
  const needsMain = cfg.mode === "classpath" && (cfg.classpath || project || cfg.main_class);

  // application
  const mainField = () => (project && project.main_classes.length > 1 ? (() => {
    const sel = el("select", {}, project.main_classes.map((c) => el("option", { value: c, selected: c === cfg.main_class }, c)));
    sel.addEventListener("change", () => { cfg.main_class = sel.value; save(); }); return sel; })() : text("main_class", "com.example.Main"));
  const modeFields = el("div");
  const renderMode = () => {
    const m = cfg.mode;
    modeFields.replaceChildren(
      m === "file" ? field("Extra classpath", text("classpath", "libraries the class needs, e.g. lib/*")) : null,
      m === "classpath" ? field("Classpath", text("classpath", "app.jar:lib/*"), "The folder with the package folders (e.g. target/classes), or JARs") : null,
      m === "jar" ? field("JAR file", pathInput(cfg.jar, "file", (v) => { cfg.jar = v; save(); })) : null,
      m === "module" ? field("Module/main class", text("module", "tornado.examples/uk.ac...MatrixMultiplication2D")) : null,
      m === "command" ? field("Command", text("command", "./run.sh {tornado_flags} --device {device}"),
        "Placeholders: {tornado_flags} {jvm_options} {device} {args}") : null,
      m === "jmh" ? el("div", {}, field("Benchmarks JAR (JMH)", pathInput(cfg.jar, "file", (v) => { cfg.jar = v; save(); })),
        field("JMH options", list("jmh_args", "MatMulBenchmark -f 1 -wi 3 -i 5"))) : null);
  };
  renderMode();
  const mode = el("select", {}, [["file", "a Java file (.java or .class)"], ["classpath", "classpath + main class"], ["jar", "JAR"], ["module", "module"],
    ["command", "own command with placeholders"], ["jmh", "JMH benchmarks"]].map(([v, l]) => el("option", { value: v, selected: cfg.mode === v }, l)));
  mode.addEventListener("change", () => { cfg.mode = mode.value; save(); renderMode(); });
  const argsStyle = el("select", {}, el("option", { value: "params", selected: cfg.args_style === "params" }, "--params \"…\""),
    el("option", { value: "positional", selected: cfg.args_style === "positional" }, "positional"));
  argsStyle.addEventListener("change", () => { cfg.args_style = argsStyle.value; save(); });
  const launcher = el("select", {}, el("option", { value: "tornado", selected: cfg.launcher !== "java" }, "tornado launcher"),
    el("option", { value: "java", selected: cfg.launcher === "java" }, "plain java + TornadoVM flags"));
  launcher.addEventListener("change", () => { cfg.launcher = launcher.value; save(); });

  // tasks
  const known = [...new Set([...(project ? project.known_tasks : []), ...(cfg.device_tasks || [])])];
  const taskBox = el("div", {},
    known.length ? el("div", { class: "tag-list" }, known.map((t) => {
      const cb = el("input", { type: "checkbox", checked: (cfg.device_tasks || []).includes(t) });
      cb.addEventListener("change", () => { const set = new Set(cfg.device_tasks || []);
        cb.checked ? set.add(t) : set.delete(t); cfg.device_tasks = [...set]; save(); });
      return el("label", {}, cb, el("span", { class: "mono" }, t)); })) : null,
    el("div", { class: "small muted", style: "margin-top:4px" }, known.length
      ? "Tasks found in earlier runs; checked tasks are placed on the selected device."
      : "Known after the first run with the TornadoVM profiler. Or type graph.task names:"),
    list("device_tasks", "s0.t0 s0.t1"));

  // devices
  const multi = goal.mode !== "run";
  const targets = sys.environment.targets;
  let stored = loadJSON("runTargets", []);
  if (from) stored = from.target && from.target.key ? [from.target.key] : stored;
  const selTargets = new Set(opts.targets === "all" || (multi && !stored.length) ? targets.filter((t) => t.device_type !== "fpga").map((t) => t.key)
    : stored.filter((k) => targets.some((t) => t.key === k)));
  if (!selTargets.size && targets.length) selTargets.add((targets.find((t) => t.is_default) || targets[0]).key);
  if (!multi && selTargets.size > 1) { const first = [...selTargets][0]; selTargets.clear(); selTargets.add(first); }
  if (javaStage) { selTargets.clear(); const jt = targets.find((t) => t.backend === "java"); if (jt) selTargets.add(jt.key); }
  if (from || opts.targets) { if (!javaStage) saveJSON("runTargets", [...selTargets]); save(); ctx.from = null; ctx.opts = {}; }  // prefill once
  const targetBox = el("div", {}, targets.map((t) => {
    const input = el("input", { type: multi ? "checkbox" : "radio", name: "profile-target", checked: selTargets.has(t.key) });
    input.addEventListener("change", () => { if (!multi) selTargets.clear();
      input.checked ? selTargets.add(t.key) : selTargets.delete(t.key); saveJSON("runTargets", [...selTargets]); renderTools(); });
    return el("label", { class: "check" }, input, el("div", {}, t.label,
      el("div", { class: "small muted" }, t.backend === "java" ? "no TornadoVM; uses the baseline arguments"
        : `${t.vendor} ${t.device_type}${t.runtime ? " · " + t.runtime : ""}`)));
  }));
  if (!targets.some((t) => t.backend !== "java")) targetBox.append(el("p", { class: "small muted" },
    "No TornadoVM devices found on this machine: set the SDK in Settings, use a GPU server, or profile an application instead."));

  // tools: only for the Custom goal
  const selTools = new Set(loadJSON("runTools", ["tornado-profiler"]));
  const toolBox = el("div");
  const renderTools = () => {
    if (goal.id !== "custom") { toolBox.replaceChildren(); return; }
    toolBox.replaceChildren(el("h4", {}, "Data sources"), ...sys.tools.map((c) => {
      const relevant = c.targets.filter((t) => selTargets.has(t.key));
      const statuses = relevant.map((t) => t.support.status);
      const usable = c.state !== "not_installed" && statuses.some((st) => st !== "unsupported");
      if (!usable) selTools.delete(c.id);
      const cb = el("input", { type: "checkbox", checked: selTools.has(c.id), disabled: !usable });
      cb.addEventListener("change", () => { cb.checked ? selTools.add(c.id) : selTools.delete(c.id); saveJSON("runTools", [...selTools]); });
      return el("label", { class: "check" }, cb, el("div", {}, c.name, " ", badge(c.state === "not_installed" ? "not_installed"
        : statuses.includes("supported") ? "supported" : statuses.includes("partial") ? "partial" : "unsupported")));
    }));
  };
  renderTools();

  // sweep
  const sw = state.sweepDraft || (state.sweepDraft = { parameter: "size", values: "128..4096x2", where: "arg", template: "" });
  if (opts.sweep) Object.assign(sw, opts.sweep);
  if (goal.id === "size") { sw.parameter = sw.parameter || "size"; sw.where = "arg"; }
  const swInput = (key, ph) => { const i = el("input", { type: "text", value: sw[key] || "", placeholder: ph });
    i.addEventListener("input", () => { sw[key] = i.value; }); return i; };
  const sweepEssentials = goal.mode === "sweep" ? el("div", { class: "form-grid" },
    field("Input sizes", swInput("values", "128..4096x2"), "List (128, 256, 512) or range start..end x factor"),
    field("Placeholder", swInput("parameter", "size"), `Write {${sw.parameter || "size"}} where the value goes in the arguments`)) : null;

  const payload = () => ({ mode: goal.mode, cfg, targets: [...selTargets], goal: goal.id, tools: [...selTools],
                           sweep: goal.mode === "sweep" ? { parameter: sw.parameter || "size", values: sw.values, where: sw.where, template: sw.template } : null });
  const startBtn = el("button", { class: "btn primary", onclick: async () => {
    if (!selTargets.size) return toast("Choose a device.");
    startBtn.disabled = true;
    try {
      if (project) { const { project: _p, ...config } = cfg; await call("save_project", { ...project, config: { ...config, project: project.id } }); }
      const pl = payload();
      const tools = goal.id === "custom" ? pl.tools : (await call("goal_tools", goal.id, "code", pl.targets)).tools;
      await startProfile(ctx, "code", pl, () => pl.sweep ? call("start_sweep", cfg, pl.targets, tools, pl.sweep)
        : call("start_run", cfg, pl.targets, tools));
    } catch (e) { /* toast shown */ } finally { startBtn.disabled = false; }
  } }, goal.mode === "sweep" ? "Start sweep" : goal.mode === "compare" ? "Start comparison" : "Start");
  const copy = copyCommandBlock(() => call("profile_command", "code", { ...payload(), host: ctx.host }));

  root.replaceChildren(el("div", { class: "split" },
    javaStage ? el("div", {}, el("div", { class: "card" }, el("h3", {}, "Runs on the JVM"),
      el("p", { class: "small" }, "Plain java, without TornadoVM: the hot methods it finds are the candidates to accelerate."),
      el("p", { class: "small muted" }, "After porting a method to TornadoVM, profile the new version in 2 · TornadoVM profiling and compare."))) :
    el("div", {},
      el("div", { class: "card" }, el("h3", {}, multi ? "Devices" : "Device"), targetBox,
        multi ? el("p", { class: "small muted" }, "Plain Java is the baseline for the speedup.") : null),
      goal.id === "custom" ? el("div", { class: "card", style: "margin-top:12px" }, toolBox) : null),
    el("div", { class: "card" },
      el("p", { class: "small muted", style: "margin:0 0 8px;text-align:right" }, "* required"),
      field("Program *", programRow), programHelp,
      needsMain ? field("Main class *", mainField(), "Full name, e.g. com.example.matmul.MatrixMultiplication") : null,
      field(goal.mode === "sweep" ? "Arguments *" : "Arguments (optional)", list("app_args", goal.mode === "sweep" ? "{size} 20" : "1024 20"),
        javaStage ? null : "Use {device} to pass the device id"),
      sweepEssentials,
      javaStage ? null : field("Tasks to place on the device (optional)", taskBox),
      el("details", { class: "advanced" }, el("summary", {}, "Advanced (all optional)"),
        field("Saved project", savedRow, "Projects keep a history; created when you choose a JAR or a folder"),
        el("div", { class: "form-grid" }, field("Launch mode", mode), javaStage ? null : field("Start with", launcher)),
        modeFields,
        el("div", { class: "form-grid" }, field("Measured repetitions", num("repetitions", 1), "Median wall time; 3–5 shows the noise"),
          field("Name", text("name"))),
        el("div", { class: "form-grid" }, field("Argument style", argsStyle), field("Warm-up launches", num("warmup_runs", 0))),
        field("JVM options", list("jvm_options", "-Xmx8g")),
        javaStage ? null : field("Plain Java extra arguments", list("baseline_args", "--sequential")),
        field("Working directory", pathInput(cfg.working_dir, "folder", (v) => { cfg.working_dir = v; save(); })),
        goal.mode === "sweep" ? el("div", {}, field("Sweep where", (() => { const sel = el("select", {}, [["arg", "placeholder in the arguments"],
          ["jvm", "JVM option template"], ["setting", "run setting"]].map(([v, l]) => el("option", { value: v, selected: sw.where === v }, l)));
          sel.addEventListener("change", () => { sw.where = sel.value; }); return sel; })()),
          field("Template / setting", swInput("template", "-Dmy.option={value} or warmup_runs"))) : null,
        javaStage ? null : el("label", { class: "check" }, (() => { const c = el("input", { type: "checkbox", checked: cfg.combine_passes });
          c.addEventListener("change", () => { cfg.combine_passes = c.checked; save(); }); return c; })(),
          el("div", { class: "small" }, "Run vendor profilers in the same launch (less accurate TornadoVM timings)"))),
      el("div", { class: "row", style: "margin-top:12px" }, startBtn, copy.btn), copy.out)));
}

// ---- An application (the user's start command) ----

async function buildApp(root, ctx) {
  const goal = ctx.goalInfo;
  let tc = { ...defaultTrace(), ...loadJSON("traceConfig", {}) };
  if (ctx.from && ctx.from.config && ctx.from.config.command) { tc = { ...defaultTrace(), ...ctx.from.config }; saveJSON("traceConfig", tc); ctx.from = null; }
  const save = () => saveJSON("traceConfig", tc);
  const form = el("div");
  const copyBox = el("div");
  const showCopy = async () => {
    copyBox.replaceChildren(el("div", { class: "card", style: "margin-bottom:12px" }, el("p", { class: "muted" }, "Looking for running JVMs…")));
    let r;
    try { r = await call("list_jvms"); } catch (e) { copyBox.replaceChildren(); return; }
    copyBox.replaceChildren(el("div", { class: "card", style: "margin-bottom:12px" },
      el("div", { class: "row", style: "justify-content:space-between" }, el("h3", {}, "Copy the start command of a running app"),
        el("button", { class: "btn", onclick: () => copyBox.replaceChildren() }, "Close")),
      el("p", { class: "small muted" }, "For apps that start Java internally (launchers, desktop apps, scripts). Stop the running copy before you start the profile."),
      r.jvms.length ? table(r.jvms.map((j) => ({ ...j, act: el("button", { class: "btn", onclick: async () => {
        const c = await call("jvm_command", j.pid);
        Object.assign(tc, { command: c.command, working_dir: c.working_dir || tc.working_dir, name: c.name || tc.name, shell: false });
        if (c.ready_url) {
          Object.assign(tc, { ready: "url", ready_value: c.ready_url, stop: tc.workload ? "after-workload" : "manual" });
          const base = c.ready_url.replace(/\/$/, "");
          if (tc.workload) tc.workload = tc.workload.replace(/https?:\/\/(127\.0\.0\.1|localhost):\d+/g, base);
        }
        save(); copyBox.replaceChildren(); render();
        toast(["Command copied into the form.", ...c.notes].join(" "), "info"); } }, "Use this command") })),
        [{ key: "pid", label: "PID" }, { key: "main", label: "Main class / JAR" }, { key: "act", label: "" }])
        : el("p", { class: "muted" }, "No running JVMs found.")));
  };
  const sources = async () => (goal.id === "custom" ? tc.sources : (await call("goal_tools", goal.id, "app", [])).tools);
  const render = () => {
    const text = (key, ph, area = false) => { const i = el(area ? "textarea" : "input", area ? { placeholder: ph } : { type: "text", value: tc[key] ?? "", placeholder: ph });
      if (area) i.value = tc[key] ?? ""; i.addEventListener("input", () => { tc[key] = i.value; save(); }); return i; };
    const num = (key) => { const i = el("input", { type: "text", inputmode: "numeric", value: String(tc[key]) });
      i.addEventListener("input", () => { const v = parseFloat(i.value); if (v > 0) { tc[key] = v; save(); } }); return i; };
    const select = (key, options, onChange) => { const sel = el("select", {}, options.map(([v, l]) => el("option", { value: v, selected: tc[key] === v }, l)));
      sel.addEventListener("change", () => { tc[key] = sel.value; save(); if (onChange) onChange(); }); return sel; };
    const shell = el("input", { type: "checkbox", checked: tc.shell });
    shell.addEventListener("change", () => { tc.shell = shell.checked; save(); });
    const startBtn = el("button", { class: "btn primary", onclick: async () => {
      startBtn.disabled = true;
      try {
        const src = await sources();
        const cfg = { ...tc, sources: src };
        await startProfile(ctx, "app", { trace: cfg, goal: goal.id, sources: src }, () => call("start_trace", cfg));
      } catch (e) { /* toast shown */ } finally { startBtn.disabled = false; }
    } }, "Start");
    const copy = copyCommandBlock(async () => call("profile_command", "app", { trace: tc, goal: goal.id, sources: await sources(), host: ctx.host }));
    form.replaceChildren(
      copyBox,
      el("div", { class: "row", style: "margin-bottom:12px" },
        el("button", { class: "btn primary", title: "Take the full Java command of an application that is running now",
          onclick: () => showCopy() }, "Copy from a running app…"),
        el("span", { class: "small muted" }, "or a preset:"),
        Object.entries(TRACE_PRESETS).map(([key, pr]) => el("button", { class: "btn", title: pr.hint, onclick: () => {
          Object.assign(tc, pr.fill); save(); render(); toast(pr.hint, "info"); } }, pr.label))),
      el("div", { class: "card" },
        field("Start command", text("command", "the command you normally use, e.g. ./start-server.sh --port 8080", true),
          "Exactly as you type it in a terminal; TornadoVM's settings are added through JAVA_TOOL_OPTIONS."),
        el("div", { class: "form-grid" },
          field("Ready when", select("ready", [["none", "right away"], ["url", "a URL answers"], ["port", "a port opens"], ["log", "a line appears in the output"]], render)),
          tc.ready !== "none" ? field(tc.ready === "url" ? "URL" : tc.ready === "port" ? "Port ([host:]port)" : "Text or regex", text("ready_value",
            tc.ready === "url" ? "http://127.0.0.1:8080/" : tc.ready === "port" ? "8080" : "Started|listening")) : null),
        field("Workload (optional)", text("workload", "e.g. curl requests in a loop, a load-test script, a client", true), "Runs through the shell once the application is ready."),
        el("div", { class: "form-grid" },
          field("Stop", select("stop", [["exit", "when the application exits"], ["after-workload", "after the workload"],
            ["after-time", "after a time"], ["manual", "when I press Stop & collect"]], render)),
          tc.stop === "after-time" ? field("Seconds after ready", num("stop_after_s")) : field("Name", text("name", "my-trace"))),
        goal.id === "custom" ? field("Record", el("div", {}, TRACE_SOURCES.map(([id, label, hint]) => {
          const cb = el("input", { type: "checkbox", checked: tc.sources.includes(id) });
          cb.addEventListener("change", () => { tc.sources = cb.checked ? [...new Set([...tc.sources, id])] : tc.sources.filter((x) => x !== id); save(); });
          return el("label", { class: "check" }, cb, el("div", {}, label, el("div", { class: "small muted" }, hint))); }))) : null,
        el("details", { class: "advanced" }, el("summary", {}, "Advanced"),
          tc.stop === "after-time" ? field("Name", text("name", "my-trace"), "Traces with the same name form a history") : null,
          el("label", { class: "check" }, shell, el("div", { class: "small" }, "Run through the shell (pipes, &&, $VARIABLES)")),
          field("Working directory", pathInput(tc.working_dir, "folder", (v) => { tc.working_dir = v; save(); })),
          el("div", { class: "form-grid" }, field("Wait for ready at most (s)", num("ready_timeout_s")), field("Time limit (s)", num("timeout_s")))),
        el("div", { class: "row", style: "margin-top:12px" }, startBtn, copy.btn), copy.out));
  };
  render();

  // started elsewhere (IDE, container, own terminal)
  const how = el("div");
  const collectName = el("input", { type: "text", value: "ide-run" });
  const collectCard = el("details", { class: "card", style: "margin-top:16px" },
    el("summary", {}, el("strong", {}, "Start it yourself (IntelliJ, a container, your terminal)"),
      el("span", { class: "small muted" }, " — paste the settings, run, then Collect")),
    el("div", { style: "margin-top:10px" },
      field("Name", collectName),
      el("button", { class: "btn", onclick: async () => {
        const src = await sources();
        const r = await call("prepare_collect", collectName.value || "ide-run", src);
        const i = r.instructions;
        const block = (title, value) => el("div", { style: "margin-top:10px" }, el("div", { class: "row", style: "justify-content:space-between" },
          el("strong", { class: "small" }, title), el("button", { class: "btn", onclick: () => copyText(value) }, "Copy")),
          el("pre", { class: "mono command" }, value));
        how.replaceChildren(el("div", { class: "hint" }, "Start your application with one of these, let it run, stop it (so files are written), then press Collect."),
          block("IntelliJ / Eclipse: VM options (Run → Edit Configurations)", i.jvm_options),
          block("macOS / Linux terminal", i.posix_shell),
          block("Windows PowerShell", i.powershell),
          block("Docker run options", i.docker),
          i.needs_output ? block("Send the application's output to this file", i.output_file) : null,
          el("div", { class: "row", style: "margin-top:10px" }, el("button", { class: "btn primary", onclick: async () => {
            const f = await call("finish_collect", r.session);
            toast(f.status === "completed" ? "Collected." : f.message, f.status === "completed" ? "info" : "error");
            go("sessions", f.session); } }, "Collect")));
      } }, "Prepare settings"), how));
  root.replaceChildren(form, ctx.host ? null : collectCard);
}

// ---- A running JVM ----

async function buildJvm(root, ctx) {
  const { sys, status } = ctx;
  const goal = ctx.goalInfo;
  const box = el("div");
  const dur = el("input", { type: "text", value: String(loadJSON("attachDuration", 30)), inputmode: "numeric" });
  const custom = new Set(["jfr"]);
  const customBox = goal.id === "custom" ? field("Record", el("div", {}, ["jfr", "async-profiler"].map((t) => {
    const c = sys.tools.find((x) => x.id === t) || { state: "not_installed", name: t };
    const cb = el("input", { type: "checkbox", checked: custom.has(t), disabled: c.state === "not_installed" });
    cb.addEventListener("change", () => { cb.checked ? custom.add(t) : custom.delete(t); });
    return el("label", { class: "check" }, cb, el("span", {}, c.name || t)); }))) : null;
  const tools = async () => (goal.id === "custom" ? [...custom] : (await call("goal_tools", goal.id, "jvm", [])).tools);
  const refresh = async () => {
    box.replaceChildren(el("p", { class: "muted" }, "Looking for running JVMs…"));
    try {
      const r = await call("list_jvms");
      box.replaceChildren(r.jvms.length ? table(r.jvms.map((j) => ({ ...j, act: el("div", { class: "row" },
        el("button", { class: "btn primary", onclick: async () => {
          saveJSON("attachDuration", parseFloat(dur.value) || 30);
          const res = await call("start_attach", j.pid, j.main, await tools(), parseFloat(dur.value) || 30);
          watchRun(res.session, status); status.scrollIntoView({ behavior: "smooth" }); } }, "Attach"),
        el("button", { class: "btn", title: "tornado-perf command", onclick: async () => {
          const c = await call("profile_command", "jvm", { pid: j.pid, goal: goal.id, tools: await tools(), duration: parseFloat(dur.value) || 30 });
          box.prepend(el("pre", { class: "mono command" }, c.command));
          copyText(c.command, `Copied: ${c.command}`); } }, "Copy as command")) })),
        [{ key: "pid", label: "PID" }, { key: "main", label: "Main class / JAR" },
         { key: "tornado", label: "", render: (j) => (j.tornado ? badge("ready", "TornadoVM") : "") }, { key: "act", label: "" }])
        : el("p", { class: "muted" }, "No running JVMs found."));
    } catch (e) { box.replaceChildren(el("p", { class: "muted" }, e.message)); }
  };
  root.replaceChildren(el("div", { class: "card" },
    el("p", { class: "small muted" }, "Records a JVM that is already running, without restarting it: hot methods, GC, threads. (TornadoVM's own profiler cannot be switched on afterwards: for that, use 2 · TornadoVM profiling → An application, which restarts it with the profiler.)"),
    el("div", { class: "form-grid" }, field("Record for (seconds)", dur), customBox),
    el("div", { class: "row" }, el("button", { class: "btn", onclick: refresh }, "Find running JVMs")), box));
  refresh();
}

// ---- progress ----

function watchRun(sessionId, container) {
  if (state.polling) clearInterval(state.polling);
  const log = el("div", { class: "log" });
  const head = el("div", { class: "row" });
  const clock = el("span", { class: "badge b-off", title: "Elapsed time" }, "⏱ 00:00");
  container.replaceChildren(head, log);
  let started = null;
  const tick = async () => {
    let res;
    try { res = await call("run_status", sessionId); } catch (e) { clearInterval(state.polling); return; }
    const s = res.session;
    started = started || Date.parse(s.created) || Date.now();
    if (res.running) clock.textContent = `⏱ ${fmtClock(Date.now() - started)}`;
    else {
      const passes = [s, ...res.children].flatMap((x) => x.passes || []);
      const total = passes.reduce((n, q) => n + (q.wall_time_s || 0), 0);
      if (total) clock.textContent = `⏱ ${fmtClock(total * 1000)}`;
    }
    const cancel = res.running ? el("button", { class: "btn danger", onclick: () => call("cancel_run", sessionId) }, "Cancel") : null;
    const stopBtn = res.running && s.kind === "trace" ? el("button", { class: "btn primary", title: "Stop the application cleanly and collect what it recorded",
      onclick: () => call("stop_trace", sessionId).then(() => toast("Stopping the application and collecting…", "info")) }, "Stop & collect") : null;
    const copyLog = el("button", { class: "btn", title: "Copy the whole progress output", onclick: () => copyText(log.textContent, "Output copied") }, "Copy");
    head.replaceChildren(el("strong", { style: "overflow-wrap:anywhere" }, s.name), badge(s.status), clock, stopBtn, cancel, copyLog,
      !res.running ? el("button", { class: "btn primary", onclick: () => go(
        s.kind === "comparison" ? "compare" : s.kind === "sweep" ? "sweeps" : "sessions", s.id) },
        s.kind === "comparison" ? "Open comparison" : s.kind === "sweep" ? "Open sweep" : "Open session") : null,
      res.children.length ? el("span", { class: "small muted" }, res.children.map((c) => `${c.target.label}: ${c.status}`).join(" · ")) : null);
    const atBottom = log.scrollTop + log.clientHeight >= log.scrollHeight - 20;
    const text = (res.log.length ? res.log.join("\n") : "") + (s.message ? `\n${s.message}` : "");
    if (text !== log.textContent) {  // rewriting unchanged text would drop the user's selection
      log.textContent = text;
      if (atBottom) log.scrollTop = log.scrollHeight;
    }
    if (!res.running) { clearInterval(state.polling); state.polling = null; }
  };
  tick();
  state.polling = setInterval(tick, 1000);
}

function watchJob(jobId, container, host) {
  if (state.polling) clearInterval(state.polling);
  const head = el("div", { class: "row" });
  const clock = el("span", { class: "badge b-off" }, "⏱ 00:00");
  container.replaceChildren(head, el("p", { class: "small muted" }, `Running on ${host} over SSH; the session is copied here when it finishes.`));
  const started = Date.now();
  const tick = async () => {
    let r;
    try { r = await call("job_status", jobId); } catch (e) { clearInterval(state.polling); return; }
    clock.textContent = `⏱ ${fmtClock(Date.now() - started)}`;
    head.replaceChildren(el("strong", {}, `On ${host}`), badge(r.running ? "running" : r.error ? "failed" : "completed"), clock,
      r.session ? el("button", { class: "btn primary", onclick: () => go("sessions", r.session) }, "Open session") : null,
      r.error ? el("span", { class: "small" }, r.error) : null);
    if (!r.running) { clearInterval(state.polling); state.polling = null; }
  };
  tick();
  state.polling = setInterval(tick, 2000);
}

// ---------- Sweeps ----------------------------------------------------------------------------

async function viewSweeps(selected) {
  const res = await call("list_sessions");
  const sweeps = res.sessions.filter((s) => s.kind === "sweep");
  const out = el("div");
  const pick = async (id) => {
    state.selectedSweep = id;
    out.replaceChildren(el("div", { class: "loading" }, "Loading…"));
    const r = await call("get_sweep", id, theme());
    const param = r.spec.parameter;
    out.replaceChildren(el("div", { class: "card" },
      el("div", { class: "row", style: "justify-content:space-between" }, el("h3", {}, r.session.name),
        el("div", { class: "row" }, badge(r.session.status),
          el("button", { class: "btn", onclick: async () => { const x = await rerunSession(id); if (x) go("run", x.session); } }, "Re-run"))),
      r.summary.length ? el("div", {}, r.summary.map((line) => el("div", { class: "hint" }, line))) : null,
      plot(r.figure, 420),
      table(r.rows.map((row) => {
        const o = { value: row.value };
        r.targets.forEach((t) => { o[t.key] = row.times[t.key]; });
        o.best = row.best ? (r.targets.find((t) => t.key === row.best) || {}).label : "–";
        o.speedup = row.speedup_vs_java;
        return o;
      }), [{ key: "value", label: param }, ...r.targets.map((t) => ({ key: t.key, label: `${t.label} (s)`, num: true })),
        { key: "best", label: "Fastest accelerator" },
        { key: "speedup", label: "vs Java", render: (o) => (o.speedup ? `${fmt(o.speedup)}x` : "–") }])));
  };
  main().replaceChildren(el("h1", {}, "Sweeps"),
    el("p", { class: "sub" }, "Input-size sweeps show from which size each device pays off; parameter sweeps find the best value. Start one with New profile (“Sweep a parameter”)."),
    el("div", { class: "split" },
      el("div", { class: "card", style: "padding:0" }, sweeps.length ? sweeps.map((s) => el("div", { class: "list-item", onclick: () => pick(s.id) },
        el("div", {}, el("div", {}, s.name), el("div", { class: "small muted" }, fmtDate(s.created))), badge(s.status)))
        : el("div", { class: "empty" }, "No sweeps yet.",
          el("div", { style: "margin-top:8px" }, el("button", { class: "btn", onclick: () => go("run", { sweep: { on: true, parameter: "size", where: "arg" } }) }, "Set up a size sweep")))),
      out));
  const first = selected || state.selectedSweep || (sweeps[0] && sweeps[0].id);
  if (first) pick(first);
}

// ---------- Sessions --------------------------------------------------------------------------

async function viewSessions(arg) {
  const selected = typeof arg === "string" ? arg : null;
  const projectFilter = arg && typeof arg === "object" ? arg.project : "";
  const res = await call("list_sessions");
  const detail = el("div");
  const items = res.sessions.filter((s) => !s.parent && (!projectFilter || s.project === projectFilter));
  const projects = Object.fromEntries(((await call("list_projects")).projects || []).map((x) => [x.id, x.name]));
  // grouped like a history: per project, per traced application, then the rest
  const groupOf = (s) => (s.kind === "trace" ? `Application · ${s.name}`
    : s.project ? `Project · ${projects[s.project] || s.project}` : s.kind === "attach" ? "Running JVMs"
      : s.kind === "import" ? "Imported" : s.kind === "comparison" || s.kind === "sweep" ? "Comparisons and sweeps" : "Java code");
  const groups = new Map();
  items.forEach((s) => { const g = groupOf(s); if (!groups.has(g)) groups.set(g, []); groups.get(g).push(s); });
  // Clean up: tick sessions (or pick failed / old ones), then delete them together
  const cleaning = state.cleaning === true;
  const picked = state.cleanPicked || (state.cleanPicked = new Set());
  [...picked].forEach((id) => { if (!items.some((s) => s.id === id)) picked.delete(id); });
  const countLabel = el("span", { class: "small muted" });
  const deleteBtn = el("button", { class: "btn danger", onclick: () => confirmDelete([...picked]) }, "Delete selected");
  function updateBar() {
    countLabel.textContent = picked.size ? `${picked.size} selected` : "Nothing selected";
    deleteBtn.disabled = !picked.size;
  }
  async function pickBy(rule) {
    const r = await call("cleanup_plan", [], rule === "failed", rule === "old" ? 30 : null);
    const top = new Set(items.map((s) => s.id));
    r.delete.filter((d) => top.has(d.id)).forEach((d) => picked.add(d.id));
    if (r.keep.length) toast(`Not ticked: ${r.keep.map((k) => `${k.name} (${k.reason})`).join("; ")}`, "info");
    rerender();
  }
  async function confirmDelete(ids) {
    if (!ids.length) return;
    const r = await call("cleanup_plan", ids);
    const baselinesGoing = r.delete.filter((d) => d.baseline).length;
    const extra = r.delete.length - ids.length;
    const msg = `Delete ${r.delete.length} session${r.delete.length === 1 ? "" : "s"} (${r.size}) and their files?`
      + (extra > 0 ? `\n${extra} of them are runs inside the comparisons or sweeps you chose.` : "")
      + (baselinesGoing ? `\n${baselinesGoing} of them ${baselinesGoing === 1 ? "is a baseline" : "are baselines"}: later runs will be compared with the previous run instead.` : "")
      + "\nThis cannot be undone.";
    if (!(await askConfirm(msg, { ok: "Delete", danger: true }))) return;
    const done = await call("delete_sessions", ids);
    picked.clear(); state.cleaning = false;
    if (ids.includes(state.selectedSession)) state.selectedSession = null;
    toast(`Deleted ${done.count} session${done.count === 1 ? "" : "s"} (${done.size}).`, "info");
    go("sessions", projectFilter ? { project: projectFilter } : undefined);
  }
  function rerender() { viewSessions(arg); }
  const cleanBar = cleaning ? el("div", { class: "card clean-bar row", style: "justify-content:space-between" },
    el("div", { class: "row" }, el("strong", {}, "Clean up"),
      el("span", { class: "small muted" }, "Tick:"),
      el("button", { class: "btn small", onclick: () => pickBy("failed") }, "Failed and cancelled"),
      el("button", { class: "btn small", onclick: () => pickBy("old") }, "Older than 30 days"),
      el("button", { class: "btn small", onclick: () => { items.forEach((s) => picked.add(s.id)); rerender(); } }, "All"),
      el("button", { class: "btn small", onclick: () => { picked.clear(); rerender(); } }, "None")),
    el("div", { class: "row" }, countLabel, deleteBtn,
      el("button", { class: "btn", onclick: () => { state.cleaning = false; picked.clear(); rerender(); } }, "Done"))) : null;
  const listBox = el("div", { class: "card", style: "padding:0" }, items.length ? [...groups.entries()].map(([g, list]) =>
    el("details", { class: "session-group", open: true }, el("summary", {}, g, el("span", { class: "small muted" }, ` ${list.length}`)),
      list.map((s) => el("div", { class: "list-item", "data-id": s.id, onclick: () => showSession(s.id, detail) },
        cleaning ? el("input", { type: "checkbox", class: "pick", "data-id": s.id, checked: picked.has(s.id),
          onclick: (e) => { e.stopPropagation(); e.target.checked ? picked.add(s.id) : picked.delete(s.id); updateBar(); } }) : null,
        el("div", { style: "flex:1" }, el("div", {}, s.name, s.is_baseline ? el("span", { class: "badge b-ready baseline-mark", title: "Later runs are compared with this one" }, "baseline") : null),
          el("div", { class: "small muted" }, `${fmtDate(s.created)} · ${s.kind}${s.target ? " · " + s.target : ""}`)),
        badge(s.status),
        el("button", { class: "bin", title: `Delete ${s.name}`, "aria-label": `Delete session ${s.name}`, "data-id": s.id,
          onclick: (e) => { e.stopPropagation(); confirmDelete([s.id]); } }, binIcon())))))
    : el("div", { class: "empty" }, "No sessions yet. Start one with New profile or import a file."));
  updateBar();
  main().replaceChildren(
    el("div", { class: "row", style: "justify-content:space-between" },
      el("div", {}, el("h1", {}, projectFilter ? "Project history" : "Sessions"),
        el("p", { class: "sub" }, projectFilter ? "Runs of this project, newest first. Open one to see its findings and the change since the previous run."
          : `Stored in ${res.folder}`)),
      el("div", { class: "row" },
        el("button", { class: "btn", onclick: async () => {
          const p = await call("choose_path", "file");
          if (p.path) { const r = await call("import_into_session", p.path); go("sessions", r.session); }
        } }, "Import file…"),
        el("button", { class: "btn", onclick: () => remoteDialog(detail) }, "Fetch from server…"),
        items.length && !cleaning ? el("button", { class: "btn icon-btn", title: "Clean up: delete several sessions at once",
          "aria-label": "Clean up…", onclick: () => { state.cleaning = true; rerender(); } }, binIcon()) : null)),
    cleanBar,
    el("div", { class: "split" }, listBox, detail));
  const first = selected || state.selectedSession || (items[0] && items[0].id);
  if (first) showSession(first, detail);
}

async function showSession(id, container) {
  state.selectedSession = id;
  const res = await call("get_session", id, theme());
  const s = res.session;
  if (s.kind === "comparison") { container.replaceChildren(el("div", { class: "card" },
    el("h3", {}, s.name), el("p", {}, `${s.children.length} runs.`),
    el("button", { class: "btn primary", onclick: () => go("compare", s.id) }, "Open comparison"))); return; }
  const sum = s.summaries;
  const corr = res.correlation;
  const artifactRows = s.artifacts.map((a) => ({ ...a, open: el("button", { class: "btn small",
    onclick: () => call("open_artifact", id, a.path, a.tool).then((r) => toast(`Opened with ${r.how}`, "info")) }, "Open") }));
  const sections = [
    { label: "Overview", render: () => el("div", {},
      el("dl", { class: "kv" }, el("dt", {}, "Target"), el("dd", {}, s.target.label || "–"),
        el("dt", {}, "Tools"), el("dd", {}, s.tools.join(", ") || "–"),
        el("dt", {}, "TornadoVM"), el("dd", {}, s.environment.tornado_version || "–"),
        el("dt", {}, "JDK"), el("dd", {}, s.environment.jdk || "–"),
        el("dt", {}, "Folder"), el("dd", { class: "mono" }, res.folder)),
      s.message ? el("div", { class: "hint warn" }, s.message) : null,
      res.log_tail && res.log_tail.length ? el("details", { open: s.status === "failed" },
        el("summary", { class: "small", style: "margin-top:10px" }, "Application output (last lines)"),
        el("div", { class: "log", style: "height:auto;max-height:320px;margin-top:6px" }, res.log_tail.join("\n"))) : null,
      el("h3", { style: "margin-top:14px" }, "Launches"),
      table(s.passes.map((p) => ({ pass: p.index, tools: p.tools.join(", "), exit: p.exit_code, wall: p.wall_time_s,
        command: el("span", { class: "mono" }, p.command.join(" ")) })),
        [{ key: "pass", label: "#" }, { key: "tools", label: "Tools" }, { key: "exit", label: "Exit" },
         { key: "wall", label: "Wall (s)", num: true }, { key: "command", label: "Command" }]),
      el("h3", { style: "margin-top:14px" }, "Artifacts"),
      table(artifactRows, [{ key: "tool", label: "Tool" }, { key: "kind", label: "Kind" }, { key: "label", label: "Label" },
        { key: "path", label: "Path" }, { key: "open", label: "" }]),
      el("div", { class: "row", style: "margin-top:12px" },
        el("button", { class: "btn", onclick: () => call("open_path", res.folder) }, "Open folder"),
        el("button", { class: "btn", onclick: async () => { const p = await call("choose_path", "file");
          if (p.path) { await call("import_into_session", p.path, "", id); showSession(id, container); } } }, "Import artifact…"),
        el("button", { class: "btn", onclick: async () => { const p = await call("choose_path", "save");
          if (p.path) { const r = await call("export_session", id, p.path); toast(`Exported to ${r.path}. Environment variable values were left out.${(r.notes || []).length ? " " + r.notes.join(" ") : ""}`, "info"); } } }, "Export…"),
        el("button", { class: "btn", onclick: async () => { const p = await call("choose_path", "save");
          if (p.path) { const r = await call("save_report", id, p.path); toast(`Report saved to ${r.path}`, "info"); } } }, "Save HTML report…"),
        el("button", { class: "btn danger", onclick: async () => { if (await askConfirm("Delete this session and its files?\nThis cannot be undone.", { ok: "Delete", danger: true })) {
          await call("delete_session", id); state.selectedSession = null; go("sessions"); } } }, "Delete"))) },
  ];
  if (sum["tornado-profiler"] && sum["tornado-profiler"].metrics) sections.push({ label: "TornadoVM", render: () => el("div", {},
    el("dl", { class: "kv" }, Object.entries(sum["tornado-profiler"].metrics).flatMap(([k, v]) =>
      [el("dt", {}, k), el("dd", {}, k.endsWith("_time") ? fmtNs(v) : fmt(v, 0))])),
    el("div", { class: "row", style: "margin:12px 0" },
      el("button", { class: "btn", onclick: () => go("pulse", { session: id }) }, "Open in TornadoPulse"),
      s.artifacts.some((a) => a.kind === "bytecodes") ? el("button", { class: "btn", onclick: () => go("viz", { session: id }) }, "Open in TornadoViz")
        : sum["tornado-bytecodes"] ? el("span", { class: "small muted" }, (sum["tornado-bytecodes"].notes || []).join(" ") || "No bytecode log was recognized.") : null),
    table(sum["tornado-profiler"].kernels, [{ key: "name", label: "Task" }, { key: "method", label: "Java method" },
      { key: "device", label: "Device" }, { key: "time_ns", label: "Kernel time", render: (r) => fmtNs(r.time_ns) }])) });
  const host = ["async-profiler", "vtune", "uprof", "perf"].filter((t) => sum[t] && sum[t].hot_methods && sum[t].hot_methods.length);
  const jfr = sum.jfr && sum.jfr.metrics ? sum.jfr : null;
  const shareCol = { key: "share", label: "Share", render: (r) => `${fmt(100 * (r.share || 0), 1)} %` };
  const methodTable = (title, hint, rows) => (rows && rows.length ? el("div", {}, el("h3", { style: "margin-top:16px" }, title),
    hint ? el("p", { class: "small muted" }, hint) : null, table(rows, [{ key: "method", label: "Method" }, shareCol])) : null);
  const renderJfr = () => {
    const m = jfr.metrics;
    const total = m.samples || m.execution_samples || 0;
    const pct = (n) => (total ? `${fmt(100 * (n || 0) / total, 0)} %` : "–");
    const known = m.busy_samples !== undefined;
    return el("div", {},
      known ? el("div", { class: "grid", style: "grid-template-columns:repeat(auto-fill,minmax(170px,1fr))" },
        [["Running Java code", m.busy_samples], ["In native code", m.native_samples], ["Idle / waiting", m.idle_samples]].map(([label, n]) =>
          el("div", { class: "card tight" }, el("div", { class: "small muted" }, label),
            el("div", { style: "font-size:20px;font-weight:600" }, pct(n)), el("div", { class: "small muted" }, `${fmt(n, 0)} samples`)))) : null,
      el("dl", { class: "kv", style: "margin-top:12px" },
        el("dt", {}, "Garbage collection"), el("dd", {}, m.gc_count ? `${fmt(m.gc_count, 0)} collections, ${fmt(m.gc_time_ms)} ms` : "none during the recording"),
        el("dt", {}, "JIT compilation"), el("dd", {}, m.jit_compilations ? `${fmt(m.jit_compilations, 0)} long compilations, ${fmt(m.jit_time_ms)} ms` : "no long compilations (≥100 ms) recorded")),
      methodTable("Your code", "Where samples first enter application code (not the JDK): usually the place to optimize.", jfr.app_methods),
      methodTable("Hot methods (running Java code)", "", jfr.hot_methods),
      methodTable("Native code", "Threads inside native code that are not just waiting: e.g. TornadoVM calls into the GPU driver.", jfr.native_methods));
  };
  const javaProfiling = !sum["tornado-profiler"] && (jfr || host.length || res.figures.flame);
  if (jfr || host.length || res.figures.flame) sections.push({ label: javaProfiling ? "Hot spots" : "Java / host", render: () => el("div", {},
    jfr ? renderJfr() : null,
    ...host.map((t) => methodTable(`Hot methods — ${t}`, "", sum[t].hot_methods)),
    res.figures.flame ? plot(res.figures.flame, 600) : null) });
  // the device kernel times of vendor tools (the tools are ToolInfo.kernelTimes in Java; TornadoVM's own are above)
  const dev = (state.system && state.system.kernel_time_tools || Object.keys(sum).filter((t) => !t.startsWith("tornado-")))
    .filter((t) => sum[t] && sum[t].kernels && sum[t].kernels.length);
  if (dev.length) sections.push({ label: "Device kernels", render: () => el("div", {}, dev.map((t) => el("div", {},
    el("h3", { style: "margin-top:10px" }, t),
    table(sum[t].kernels, [{ key: "name", label: "Kernel" }, { key: "calls", label: "Calls", num: true },
      { key: "time_ns", label: "Total time", render: (r) => fmtNs(r.time_ns) }])))) });
  if (corr.has_tornado_data) sections.push({ label: "Correlation", render: () => el("div", {},
    el("p", { class: "small muted" }, "TornadoVM tasks joined with device kernels (by Java method name) and host samples."),
    table(corr.rows, [{ key: "task", label: "Task" }, { key: "method", label: "Java method" },
      { key: "tornado_kernel_ns", label: "TornadoVM kernel", render: (r) => fmtNs(r.tornado_kernel_ns) },
      { key: "device_kernel_ns", label: "Device kernel", render: (r) => fmtNs(r.device_kernel_ns) },
      { key: "dk", label: "Matched kernels", render: (r) => r.device_kernels.map((k) => `${k.name} (${k.tool})`).join(", ") || "–" },
      { key: "host", label: "Host share", render: (r) => (r.host_samples_share ? `${fmt(100 * r.host_samples_share, 1)} %` : "–") }]),
    corr.unmatched_device_kernels.length ? el("div", {}, el("h3", { style: "margin-top:14px" }, "Other device kernels"),
      table(corr.unmatched_device_kernels, [{ key: "name", label: "Kernel" }, { key: "tool", label: "Tool" },
        { key: "time_ns", label: "Time", render: (r) => fmtNs(r.time_ns) }])) : null) });
  if (sum.jmh && sum.jmh.benchmarks) sections.splice(1, 0, { label: "JMH", render: () => table(sum.jmh.benchmarks.map((b) => ({
    ...b, params: Object.entries(b.params || {}).map(([k, v]) => `${k}=${v}`).join(", "),
    result: `${fmt(b.score, 4)} ± ${fmt(b.error, 4)} ${b.unit}` })),
    [{ key: "benchmark", label: "Benchmark" }, { key: "mode", label: "Mode" }, { key: "params", label: "Params" },
     { key: "result", label: "Score" }]) });
  if (s.config && s.config.app && s.status !== "running") {
    sections.unshift({ label: "Inside the run", render: () => {
      const box = el("div", { class: "loading" }, "Analyzing…");
      call("app_view", id, theme()).then((d) => box.replaceWith(renderInside(d, id))).catch(() => box.remove());
      return box; } });
  }
  if ((s.kind === "run" || s.kind === "attach" || s.kind === "trace") && s.status !== "running") {
    sections.splice(1, 0, { label: "Findings", render: () => {
      const box = el("div", { class: "loading" }, "Analyzing…");
      call("advise", id).then((a) => box.replaceWith(renderAdvice(a, id))).catch(() => box.remove());
      return box; } });
    sections.splice(2, 0, { label: "Before/after", render: () => {
      const box = el("div", { class: "loading" }, "Comparing with the baseline or the previous run…");
      call("get_diff", id).then((d) => box.replaceWith(renderDiff(d))).catch(() => box.remove());
      return box; } });
  }
  const notes = Object.entries(sum).flatMap(([t, v]) => (v.notes || []).map((n) => `${t}: ${n}`));
  const rerunBtn = s.kind === "run" || (s.kind === "trace" && s.config.command) ? el("button", { class: "btn primary", onclick: async () => {
    const r = await rerunSession(id);
    if (!r) return;
    go(javaProfiling ? "java" : "tornado", { kind: s.kind === "trace" ? "app" : "code", watch: r.session }); } }, "Re-run") : null;
  const listed = (await call("list_sessions")).sessions.find((x) => x.id === id);
  const isBase = listed && listed.is_baseline;
  const baselineBtn = (s.kind === "run" || s.kind === "trace") && s.status === "completed" ? el("button", { class: "btn",
    title: isBase ? "Stop comparing later runs with this one" : "Compare every later run of this project/application on this device with this one",
    onclick: async () => { await call(isBase ? "clear_baseline" : "set_baseline", id);
      toast(isBase ? "Baseline cleared" : "Set as baseline: later runs show the change against it", "info"); go("sessions", id); } },
    isBase ? "Clear baseline" : "Set as baseline") : null;
  container.replaceChildren(el("div", { class: "card" },
    el("div", { class: "row", style: "justify-content:space-between" }, el("h3", {}, s.name),
      el("div", { class: "row" }, isBase ? el("span", { class: "badge b-ready" }, "baseline") : null, badge(s.status), baselineBtn, rerunBtn)),
    notes.length ? el("ul", { class: "small muted" }, notes.map((n) => el("li", {}, n))) : null,
    tabs(javaProfiling ? [...sections.filter((x) => x.label === "Hot spots"), ...sections.filter((x) => x.label !== "Hot spots")]
      : sections)));
}

async function remoteDialog(container) {
  const settings = (await call("get_settings")).settings;
  const hosts = settings.remote_hosts || [];
  const host = el("input", { type: "text", value: hosts[0] || "", placeholder: "me@gpu-server", list: "remote-hosts" });
  const out = el("div");
  container.replaceChildren(el("div", { class: "card" }, el("h3", {}, "Fetch sessions from a GPU server"),
    el("p", { class: "small muted" }, "Runs tornado-perf on the server over SSH (your SSH config and keys) and copies sessions here. "
      + "Capture there with: tornado-perf run|compare|sweep … — or from here with: tornado-perf remote HOST compare …"),
    el("datalist", { id: "remote-hosts" }, hosts.map((h) => el("option", { value: h }))),
    el("div", { class: "with-btn" }, host, el("button", { class: "btn", onclick: async () => {
      out.replaceChildren(el("p", { class: "muted" }, "Connecting…"));
      try {
        const r = await call("remote_list", host.value.trim());
        out.replaceChildren(table(r.sessions.filter((x) => !x.parent).map((x) => ({ ...x, act: el("button", { class: "btn", onclick: async () => {
          const f = await call("remote_fetch", host.value.trim(), x.id); go("sessions", f.session); } }, "Fetch") })),
          [{ key: "name", label: "Session" }, { key: "status", label: "Status" }, { key: "target", label: "Target" }, { key: "act", label: "" }],
          { empty: "No sessions on the server." }));
      } catch (e) { out.replaceChildren(el("p", { class: "muted" }, e.message)); }
    } }, "List sessions")), out));
}

function renderDiff(d) {
  if (!d.diff) return el("p", { class: "muted" }, "No earlier run of this project on this device yet. Re-run after a change to see before/after; "
    + "“Set as baseline” pins a run that every later run is compared with.");
  const x = d.diff;
  const label = d.against === "baseline" ? "Against the baseline" : d.against === "chosen" ? "Against the chosen run" : "Since the previous run";
  const cell = (r, k) => (r[k] === null || r[k] === undefined ? "–" : r.unit === "ns" ? fmtNs(r[k]) : `${fmt(r[k], 3)} ${r.unit}`);
  return el("div", {},
    el("h3", {}, label),
    el("p", {}, el("strong", {}, x.summary), el("span", { class: "small muted" }, ` (before: ${fmtDate(d.before.created)})`),
      " ", el("button", { class: "btn", onclick: () => go("sessions", d.before.id) }, d.against === "baseline" ? "Open baseline" : "Open previous run")),
    table(x.rows, [{ key: "metric", label: "Metric" }, { key: "b", label: "Before", render: (r) => cell(r, "before") },
      { key: "a", label: "After", render: (r) => cell(r, "after") },
      { key: "c", label: "Change", render: (r) => (r.change === null ? "–" : `${r.change > 0 ? "+" : ""}${fmt(100 * r.change, 1)} %`) },
      { key: "v", label: "", render: (r) => (r.verdict ? badge(r.verdict) : "") }]),
    x.tasks.length ? el("div", {}, el("h3", { style: "margin-top:14px" }, "Kernel time per task"),
      table(x.tasks, [{ key: "task", label: "Task" }, { key: "b", label: "Before", render: (r) => fmtNs(r.before) },
        { key: "a", label: "After", render: (r) => fmtNs(r.after) },
        { key: "c", label: "Change", render: (r) => (r.change === null ? "–" : `${r.change > 0 ? "+" : ""}${fmt(100 * r.change, 1)} %`) }])) : null);
}

async function tryIt(sessionId, kind) {
  if (kind === "repetitions") { const r = await rerunSession(sessionId, { repetitions: 5, warmup_runs: 1 }); return r && go("run", r.session); }
  if (kind === "warmup") { const r = await rerunSession(sessionId, { warmup_runs: 2, repetitions: 3 }); return r && go("run", r.session); }
  if (kind === "compare-devices") {
    return go("profile", { kind: "code", from: sessionId, goal: "devices", targets: "all" });
  }
  if (kind === "size-sweep") {
    return go("profile", { kind: "code", from: sessionId, goal: "size", targets: "all",
                           sweep: { parameter: "size", values: "128..4096x2", where: "arg" } });
  }
  if (kind === "parameter-sweep") {
    return go("profile", { kind: "code", from: sessionId, goal: "size", sweep: { parameter: "wg", values: "8, 16, 32, 64, 128, 256", where: "arg" } });
  }
  toast("This experiment is not available yet.", "info");
}

function renderAdvice(advice, sessionId) {
  const runs = advice.runs || [];
  const total = runs.reduce((n, r) => n + r.findings.filter((f) => f.severity !== "info").length, 0);
  const copy = (textValue) => copyText(textValue, "Copied: paste it into TornadoInsight's code transformation or an issue.");
  return el("div", {},
    el("p", { class: "muted" }, total ? `${total} finding(s), most important first. Each one shows the numbers behind it and a concrete fix.`
      : "No bottleneck found by the advisor rules."),
    ...runs.map((r) => el("div", {},
      runs.length > 1 ? el("h3", { style: "margin-top:14px" }, r.target) : null,
      ...r.findings.map((f) => el("div", { class: `finding ${f.severity}` },
        el("div", { class: "row", style: "justify-content:space-between" },
          el("strong", {}, f.title),
          el("div", { class: "row" }, f.impact_share ? el("span", { class: "small muted" }, `${fmt(100 * f.impact_share, 0)} % of time`) : null,
            badge(f.severity))),
        el("p", {}, f.explanation),
        el("p", {}, el("strong", {}, "Fix: "), f.fix),
        f.snippet ? el("pre", {}, f.snippet) : null,
        Object.keys(f.evidence || {}).length ? el("details", {}, el("summary", { class: "small" }, "Evidence"),
          el("dl", { class: "kv small" }, Object.entries(f.evidence).flatMap(([k, v]) =>
            [el("dt", {}, k), el("dd", {}, Array.isArray(v) ? v.join("; ") : typeof v === "number" ? fmt(v, 3) : String(v))]))) : null,
        f.tasks && f.tasks.length ? el("div", { class: "small muted" }, "Affects: ",
          [...new Set(f.tasks.map((t) => t.method || t.task))].join(", ")) : null,
        el("div", { class: "row" },
          f.next ? el("button", { class: "btn primary", title: "Opens New profile with the same target and this goal",
            onclick: () => go("profile", { from: r.session, goal: f.next.goal }) }, `Run next: ${f.next.label}`) : null,
          f.try_it ? el("button", { class: "btn", onclick: () => tryIt(r.session, f.try_it.kind) }, `Try it: ${f.try_it.description}`) : null,
          el("button", { class: "btn", title: "Structured description for TornadoInsight's LLM-assisted code transformation",
            onclick: () => copy(f.prompt_context) }, "Copy for TornadoInsight"),
          f.docs ? el("button", { class: "btn", onclick: () => call("open_path", f.docs) }, "Docs") : null))))));
}

// ---------- Compare ---------------------------------------------------------------------------

async function viewCompare(selected) {
  const res = await call("list_sessions");
  if (selected) { state.compareSel = new Set([selected]); }
  const out = el("div");
  const candidates = res.sessions.filter((s) => s.kind === "comparison" || (s.kind === "run" && s.status === "completed"));
  const picker = el("div", { class: "card" }, el("h3", {}, "Sessions to compare"),
    candidates.length ? candidates.map((s) => {
      const cb = el("input", { type: "checkbox", checked: state.compareSel.has(s.id) });
      cb.addEventListener("change", () => { cb.checked ? state.compareSel.add(s.id) : state.compareSel.delete(s.id); render(); });
      return el("label", { class: "check" }, cb, el("div", {}, s.name,
        el("div", { class: "small muted" }, `${fmtDate(s.created)} · ${s.kind}${s.parent ? " (part of a comparison)" : ""}`)));
    }) : el("p", { class: "muted" }, "Run the same application on several targets from the Run page first."));
  async function render() {
    if (!state.compareSel.size) { out.replaceChildren(el("div", { class: "empty" }, "Select a comparison or several runs.")); return; }
    const r = await call("get_comparison", [...state.compareSel], theme());
    out.replaceChildren(
      el("h2", {}, "Results"),
      table(r.rows, [{ key: "label", label: "Target" }, { key: "status", label: "Status", render: (x) => badge(x.status) },
        { key: "wall_time_s", label: "Wall (s)", num: true },
        { key: "speedup", label: "Speedup vs Java", render: (x) => (x.speedup ? `${fmt(x.speedup)}x` : "–") },
        { key: "k", label: "Kernel", render: (x) => (x.task_graph_time_ns ? fmtNs(x.kernel_time_ns) : "–") },
        { key: "t", label: "Transfers", render: (x) => (x.task_graph_time_ns ? fmtNs(x.copy_in_time_ns + x.copy_out_time_ns) : "–") },
        { key: "d", label: "Dispatch", render: (x) => (x.task_graph_time_ns ? fmtNs(x.dispatch_time_ns) : "–") },
        { key: "f", label: "First/warm", render: (x) => (x.first_to_warm ? `${fmt(x.first_to_warm, 1)}x` : "–") },
        { key: "gc", label: "GC (ms)", render: (x) => fmt(x.gc_time_ms) }],
        { onRow: (x) => go("sessions", x.session) }),
      el("h2", {}, "Observations"),
      el("div", {}, r.hints.length ? r.hints.map((h) => el("div", { class: `hint ${h.level}` },
        h.target ? el("strong", {}, `${h.target}: `) : null, h.text,
        h.action ? el("span", { class: "small muted" }, ` → profile with ${state.system ? (state.system.tool_names[h.action] || h.action) : h.action}`) : null))
        : el("p", { class: "muted" }, "No observations.")),
      el("div", { class: "grid", style: "grid-template-columns:1fr 1fr" },
        el("div", { class: "card" }, plot(r.figures.wall)), el("div", { class: "card" }, plot(r.figures.breakdown))),
      r.advice ? el("div", {}, el("h2", {}, "Findings per device"), renderAdvice(r.advice)) : null);
  }
  main().replaceChildren(el("h1", {}, "Compare devices"),
    el("p", { class: "sub" }, "The same Java application on plain Java, the multi-core CPU and each GPU: where should it run, and why?"),
    el("div", { class: "split" }, picker, out));
  render();
}

// ---------- TornadoPulse ----------------------------------------------------------------------

async function viewPulse(arg) {
  const src = state.pulse || {};
  if (arg && arg.session) { src.session = arg.session; src.path = ""; } else if (src.path && !arg) { /* keep */ }
  if (!(arg && arg.session) && !src.session) src.fromSession = src.fromSession || "";
  state.pulse = src;
  src.unit = src.unit || "ms";
  const body = el("div");
  const unit = el("select", {}, ["ns", "us", "ms", "sec"].map((u) => el("option", { value: u, selected: src.unit === u }, u)));
  unit.addEventListener("change", () => { src.unit = unit.value; load(); });
  async function load() {
    if (!src.path && !src.session) { body.replaceChildren(el("div", { class: "empty" },
      "Open a TornadoVM profiler log (--enableProfiler silent --dumpProfiler FILE) or a TornadoVMPulse CSV.")); return; }
    body.replaceChildren(el("div", { class: "loading" }, "Analyzing…"));
    const r = await call("pulse_view", src.path || "", src.session || "", src.unit, src.graph || "", theme());
    if (src.session) src.fromSession = src.session;
    src.path = r.path; src.session = "";
    let vizLink = null;
    if (src.fromSession) {
      const ss = (await call("get_session", src.fromSession, theme())).session;
      vizLink = ss.artifacts.some((a) => a.kind === "bytecodes")
        ? el("button", { class: "btn", onclick: () => go("viz", { session: ss.id }) }, "Same run in TornadoViz")
        : el("span", { class: "small muted" }, ss.config && ss.config.app
          ? "No bytecode log in this recording: record at depth “Detailed” to see it in TornadoViz."
          : "No bytecode log in this session (record with the TornadoVM bytecode log to see it in TornadoViz).");
    }
    const graph = el("select", {}, r.graphs.map((g) => el("option", { value: g, selected: g === r.graph }, g)));
    graph.addEventListener("change", () => { src.graph = graph.value; load(); });
    const u = r.unit;
    body.replaceChildren(
      el("p", { class: "small muted mono" }, r.path),
      el("div", { class: "grid" }, Object.entries(r.totals).map(([k, v]) => el("div", { class: "card tight" },
        el("div", { class: "small muted" }, k.replace(/_/g, " ")),
        el("div", { style: "font-size:18px;font-weight:600" }, k.endsWith("_time") ? `${fmt(v, 3)} ${u}` : fmt(v, 0))))),
      el("div", { class: "row", style: "justify-content:space-between" },
        el("p", { class: "small muted" }, `Devices: ${r.devices.join(", ") || "n/a"} · Backends: ${r.backends.join(", ") || "n/a"}`), vizLink),
      tabs([
        { label: "Task time", render: () => el("div", {}, el("p", { class: "muted" }, r.help.task_time),
          plot(r.figures.task_time_bar), plot(r.figures.task_time_pie)) },
        { label: "Execution breakdown", render: () => el("div", {}, el("p", { class: "muted" }, r.help.breakdown),
          table(r.tables.breakdown), plot(r.figures.breakdown_stacked), plot(r.figures.breakdown_sunburst, 520)) },
        { label: "Task graph", render: () => el("div", {}, field("Task graph", graph), el("p", { class: "muted" }, r.help.task_graph),
          r.figures.task_graph ? plot(r.figures.task_graph) : null) },
        { label: "Transfers", render: () => el("div", {}, el("p", { class: "muted" }, r.help.copy), table(r.tables.copy), plot(r.figures.copy)) },
        { label: "Memory & power", render: () => el("div", {}, el("p", { class: "muted" }, r.help.memory), plot(r.figures.memory),
          el("p", { class: "muted" }, r.help.power), plot(r.figures.power)) },
        { label: "First vs warm", render: () => el("div", {}, el("p", { class: "muted" },
          "First execution (includes JIT compilation and first transfers) vs. the mean of later executions."),
          table(r.tables.first_vs_warm, null, { empty: "Needs the raw profiler log (not CSV)." })) },
        { label: "Statistics", render: () => table(r.tables.summary) },
      ]),
      el("div", { class: "row", style: "margin-top:12px" }, el("button", { class: "btn", onclick: async () => {
        const p = await call("choose_path", "save"); if (p.path) { await call("pulse_csv", r.path, p.path); toast("CSV saved", "info"); } } }, "Save CSV…")));
  }
  main().replaceChildren(
    el("div", { class: "row", style: "justify-content:space-between" },
      el("div", {}, el("h1", {}, "TornadoPulse"), el("p", { class: "sub" }, "TornadoVM profiler log analysis.")),
      el("div", { class: "row" }, el("label", { class: "row small" }, "Time unit", unit),
        el("button", { class: "btn primary", onclick: async () => { const p = await call("choose_path", "file");
          if (p.path) { src.path = p.path; src.session = ""; src.fromSession = ""; src.graph = ""; load(); } } }, "Open log…"))),
    body);
  load();
}

// ---------- TornadoViz ------------------------------------------------------------------------

async function viewViz(arg) {
  const src = state.viz || {};
  if (arg && arg.session) { src.session = arg.session; src.path = ""; }
  state.viz = src;
  const body = el("div");
  async function load() {
    if (!src.path && !src.session) { body.replaceChildren(el("div", { class: "empty" },
      "Open a TornadoVM bytecode log (output of a run with --printBytecodes; from TornadoVM 8.3.1, --printBytecodes=legacy).")); return; }
    body.replaceChildren(el("div", { class: "loading" }, "Analyzing…"));
    let r;
    try { r = await call("viz_view", src.path || "", src.session || "", theme()); } catch (e) {
      body.replaceChildren(el("div", { class: "empty" }, `Could not open the bytecode log: ${e.message}`)); src.session = ""; return; }
    src.path = r.path; src.session = "";
    body.replaceChildren(
      el("p", { class: "small muted mono" }, r.path),
      el("div", { class: "grid" }, Object.entries(r.metrics).map(([k, v]) => el("div", { class: "card tight" },
        el("div", { class: "small muted" }, k), el("div", { style: "font-size:18px;font-weight:600" }, fmt(v, 0))))),
      el("p", { class: "small muted" }, `Devices: ${r.devices.join(", ")}`),
      tabs([
        { label: "Task graphs", render: () => el("div", {}, plot(r.figures.dependencies, 520), table(r.tasks)) },
        { label: "Memory timeline", render: () => el("div", {}, el("p", { class: "muted" }, r.help), plot(r.figures.memory_timeline, 520)) },
        { label: "Object flow", render: () => plot(r.figures.object_flow, 520) },
        { label: "Memory usage", render: () => el("div", {}, plot(r.figures.memory_usage), plot(r.figures.object_persistence)) },
        { label: "Bytecodes", render: () => el("div", {}, plot(r.figures.bytecode_distribution), table(r.bytecodes)) },
      ]));
  }
  main().replaceChildren(
    el("div", { class: "row", style: "justify-content:space-between" },
      el("div", {}, el("h1", {}, "TornadoViz"), el("p", { class: "sub" }, "TornadoVM bytecode execution analysis.")),
      el("button", { class: "btn primary", onclick: async () => { const p = await call("choose_path", "file");
        if (p.path) { src.path = p.path; src.session = ""; load(); } } }, "Open log…")),
    body);
  load();
}

// ---------- Settings --------------------------------------------------------------------------

async function viewSettings() {
  const res = await call("get_settings");
  const s = res.settings;
  const draft = { tornado_sdk: s.tornado_sdk, java_home: s.java_home, sessions_dir: s.sessions_dir,
                  tool_paths: { ...s.tool_paths }, remote_hosts: [...(s.remote_hosts || [])],
                  remote_command: s.remote_command || "tornado-perf" };
  const hostsInput = el("input", { type: "text", value: draft.remote_hosts.join(", "), placeholder: "me@gpu-server, lab-node-3" });
  hostsInput.addEventListener("input", () => { draft.remote_hosts = hostsInput.value.split(",").map((h) => h.trim()).filter(Boolean); });
  const remoteCmd = el("input", { type: "text", value: draft.remote_command });
  remoteCmd.addEventListener("input", () => { draft.remote_command = remoteCmd.value.trim() || "tornado-perf"; });
  main().replaceChildren(
    el("h1", {}, "Settings"),
    el("p", { class: "sub" }, "Leave a field empty to use automatic detection (environment variables, PATH and standard install folders)."),
    el("div", { class: "card" },
      field("TornadoVM SDK folder", pathInput(draft.tornado_sdk, "folder", (v) => { draft.tornado_sdk = v; }), "Default: $TORNADO_SDK or `tornado` on PATH"),
      field("JDK home", pathInput(draft.java_home, "folder", (v) => { draft.java_home = v; }), "Default: $JAVA_HOME or `java` on PATH"),
      field("Sessions folder", pathInput(draft.sessions_dir, "folder", (v) => { draft.sessions_dir = v; }), `Default: ${s.sessions_path}`)),
    el("h2", {}, "GPU servers"),
    el("div", { class: "card" },
      field("SSH destinations", hostsInput, "Used by Sessions → Fetch from server; ssh uses your own config and keys"),
      field("tornado-perf command on the servers", remoteCmd, "e.g. ~/.local/bin/tornado-perf")),
    el("h2", {}, "Tool locations"),
    el("div", { class: "card" }, res.tools.map((t) => field(t.name, pathInput(draft.tool_paths[t.id], "folder",
      (v) => { if (v) draft.tool_paths[t.id] = v; else delete draft.tool_paths[t.id]; }), "Executable or install folder"))),
    el("div", { class: "row", style: "margin-top:14px" }, el("button", { class: "btn primary", onclick: async () => {
      state.system = await call("save_settings", draft); toast("Saved. System re-scanned.", "info"); } }, "Save and re-scan")));
}

// ---------- menu bar ---------------------------------------------------------------------------

// The window's menus come from Java (api.menus: [{title, items: [{id, title} | {separator} | {title, items}]}]);
// choosing an item runs it in Java (api.menu_action). Without them (an older bridge) the bar stays hidden.
let openMenu = null;
function closeMenus() {
  document.querySelectorAll(".menu-pop").forEach((p) => p.remove());
  document.querySelectorAll(".menubar > button.open").forEach((b) => b.classList.remove("open"));
  openMenu = null;
}
function menuPopup(items, x, y) {
  const pop = el("div", { class: "menu-pop", role: "menu" });
  for (const it of items) {
    if (it.separator) { pop.append(el("hr")); continue; }
    const b = el("button", { role: "menuitem" }, it.title, it.items ? el("span", { class: "muted" }, "›") : "");
    b.addEventListener("click", (e) => {
      e.stopPropagation();
      if (it.items) {
        const r = b.getBoundingClientRect();
        document.querySelectorAll(".menu-pop.sub").forEach((p) => p.remove());
        menuPopup(it.items, r.right + 2, r.top).classList.add("sub");
        return;
      }
      closeMenus();
      window.pywebview.api.menu_action(it.id).then((r) => { if (r && r.error) toast(r.error); });
    });
    pop.append(b);
  }
  pop.style.left = `${x}px`; pop.style.top = `${y}px`;
  document.body.append(pop);
  return pop;
}
async function buildMenus() {
  const api = window.pywebview.api;
  let menus;
  try { menus = (await api.menus()).menus; } catch (e) { return; }
  if (!Array.isArray(menus) || !menus.length) return;
  const bar = document.getElementById("menubar");
  bar.replaceChildren();
  for (const m of menus) {
    const b = el("button", { role: "menuitem", "aria-haspopup": "true" }, m.title);
    b.addEventListener("click", (e) => {
      e.stopPropagation();
      const again = openMenu === m.title;
      closeMenus();
      if (again) return;
      const r = b.getBoundingClientRect();
      b.classList.add("open");
      openMenu = m.title;
      menuPopup(m.items, r.left, r.bottom + 2);
    });
    bar.append(b);
  }
  bar.hidden = false;
  document.addEventListener("click", closeMenus);
  document.addEventListener("keydown", (e) => { if (e.key === "Escape") closeMenus(); });
}

// ---------- boot ------------------------------------------------------------------------------

function boot() {
  document.querySelectorAll("#nav button").forEach((b) => b.addEventListener("click", () => go(b.dataset.view)));
  document.querySelectorAll("#theme-switch button").forEach((b) => {
    b.classList.toggle("active", b.dataset.theme === themeChoice());
    b.addEventListener("click", () => setTheme(b.dataset.theme));
  });
  if (window.matchMedia) matchMedia("(prefers-color-scheme: dark)").addEventListener("change", () => {
    if (themeChoice() === "auto") go(state.view, state.viewArg); });
  document.getElementById("foot").textContent = "Apache-2.0 · runs locally, no server";
  // Deep link from the command line (e.g. TornadoInsight): index.html#sessions=<id>
  const m = /^#(sessions|compare)=([\w.-]+)$/.exec(location.hash);
  if (m) go(m[1], m[2]); else go("home");
  buildMenus();
}
if (window.pywebview && window.pywebview.api) boot();
else window.addEventListener("pywebviewready", boot, { once: true });
