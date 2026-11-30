// SPDX-License-Identifier: Apache-2.0
// TornadoVM Performance Toolkit UI. Talks to Python only through window.pywebview.api.
// All untrusted text (logs, file contents, tool output) is inserted with textContent.
"use strict";

const state = { view: "system", system: null, runConfig: null, pulse: null, viz: null, polling: null,
                selectedSession: null, compareSel: new Set() };
const theme = () => (window.matchMedia && matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light");
const main = () => document.getElementById("main");

// ---------- helpers ---------------------------------------------------------------------------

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

const views = { system: viewSystem, run: viewRun, sessions: viewSessions, compare: viewCompare,
                pulse: viewPulse, viz: viewViz, settings: viewSettings };

function go(view, arg) {
  state.view = view;
  document.querySelectorAll("#nav button").forEach((b) => b.classList.toggle("active", b.dataset.view === view));
  if (state.polling && view !== "run") { clearInterval(state.polling); state.polling = null; }
  main().replaceChildren(el("div", { class: "loading" }, "Loading…"));
  Promise.resolve(views[view](arg)).catch((e) => {
    main().replaceChildren(el("div", { class: "empty" }, `Could not load this view: ${e.message}`));
  });
}

async function system(refresh = false) {
  if (!state.system || refresh) state.system = await call("get_system", refresh);
  return state.system;
}

// ---------- System ----------------------------------------------------------------------------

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

// ---------- Run -------------------------------------------------------------------------------

function defaultRunConfig() {
  return { name: "my-app", mode: "classpath", classpath: "", main_class: "", jar: "", module: "", command: "",
           app_args: [], args_style: "params", jvm_options: [], device_tasks: [], baseline_args: [],
           working_dir: "", env: {}, timeout_s: 3600, combine_passes: false, tool_options: {} };
}

async function viewRun(sessionId) {
  const sys = await system();
  if (!state.runConfig) {
    try { state.runConfig = JSON.parse(localStorage.getItem("runConfig")) || defaultRunConfig(); }
    catch (e) { state.runConfig = defaultRunConfig(); }
  }
  const cfg = state.runConfig;
  const save = () => { try { localStorage.setItem("runConfig", JSON.stringify(cfg)); } catch (e) { /* ignore */ } };
  const text = (key, ph) => { const i = el("input", { type: "text", value: cfg[key] || "", placeholder: ph || "" });
    i.addEventListener("input", () => { cfg[key] = i.value; save(); }); return i; };
  const list = (key, ph) => { const i = el("input", { type: "text", value: joinArgs(cfg[key]), placeholder: ph || "" });
    i.addEventListener("input", () => { cfg[key] = splitArgs(i.value); save(); }); return i; };

  const modeFields = el("div");
  const renderMode = () => {
    const m = cfg.mode;
    modeFields.replaceChildren(
      m === "classpath" ? el("div", { class: "form-grid" }, field("Classpath", text("classpath", "app.jar:lib/*")),
        field("Main class", text("main_class", "com.example.Main"))) : null,
      m === "jar" ? field("JAR file", pathInput(cfg.jar, "file", (v) => { cfg.jar = v; save(); })) : null,
      m === "module" ? field("Module/main class", text("module", "tornado.examples/uk.ac...MatrixMultiplication2D")) : null,
      m === "command" ? field("Command", text("command", "./run.sh {tornado_flags} --device {device}"),
        "Placeholders: {tornado_flags} {jvm_options} {device} {args}") : null);
  };
  const mode = el("select", {}, ["classpath", "jar", "module", "command"].map((m) =>
    el("option", { value: m, selected: cfg.mode === m }, m)));
  mode.addEventListener("change", () => { cfg.mode = mode.value; save(); renderMode(); });
  renderMode();
  const argsStyle = el("select", {}, el("option", { value: "params", selected: cfg.args_style === "params" }, "--params \"…\""),
    el("option", { value: "positional", selected: cfg.args_style === "positional" }, "positional"));
  argsStyle.addEventListener("change", () => { cfg.args_style = argsStyle.value; save(); });

  const targets = sys.environment.targets;
  const selTargets = new Set(JSON.parse(localStorage.getItem("runTargets") || "[]").filter((k) => targets.some((t) => t.key === k)));
  if (!selTargets.size && targets.length) selTargets.add(targets[0].key);
  const selTools = new Set(JSON.parse(localStorage.getItem("runTools") || '["tornado-profiler"]'));
  const toolBox = el("div");
  const persistSel = () => { try { localStorage.setItem("runTargets", JSON.stringify([...selTargets]));
    localStorage.setItem("runTools", JSON.stringify([...selTools])); } catch (e) { /* ignore */ } };

  const renderTools = () => {
    toolBox.replaceChildren(...sys.tools.map((c) => {
      const relevant = c.targets.filter((t) => selTargets.has(t.key));
      const statuses = relevant.map((t) => t.support.status);
      const usable = c.state !== "not_installed" && statuses.some((s) => s !== "unsupported");
      if (!usable) selTools.delete(c.id);
      const cb = el("input", { type: "checkbox", checked: selTools.has(c.id), disabled: !usable });
      cb.addEventListener("change", () => { cb.checked ? selTools.add(c.id) : selTools.delete(c.id); persistSel(); renderManual(); });
      const why = c.state === "not_installed" ? "not installed"
        : relevant.map((t) => `${t.label}: ${t.support.status}${t.support.reason ? " — " + t.support.reason : ""}`).join("\n");
      return el("label", { class: "check", title: why }, cb,
        el("div", {}, el("div", {}, c.name, " ", badge(c.state === "not_installed" ? "not_installed"
          : statuses.includes("supported") ? "supported" : statuses.includes("partial") ? "partial" : "unsupported")),
          el("div", { class: "small muted" }, c.state === "not_installed" ? "Not installed — see System page"
            : relevant.length === 1 ? (relevant[0].support.reason || relevant[0].support.captures) : "")));
    }));
  };
  const manualBox = el("div");
  const renderManual = () => {
    manualBox.replaceChildren(...[...selTools].filter((t) => sys.manual[t]).map((t) => el("div", { class: "hint warn" },
      el("strong", {}, `${sys.tool_names[t]}: guided capture`),
      el("ol", {}, sys.manual[t].map((s) => el("li", {}, s))),
      el("button", { class: "btn", onclick: () => call("launch_tool_gui", t) }, "Open Radeon Developer Panel"))));
  };
  const targetBox = el("div", {}, targets.map((t) => {
    const cb = el("input", { type: "checkbox", checked: selTargets.has(t.key) });
    cb.addEventListener("change", () => { cb.checked ? selTargets.add(t.key) : selTargets.delete(t.key); persistSel(); renderTools(); });
    return el("label", { class: "check" }, cb, el("div", {}, t.label,
      el("div", { class: "small muted" }, `${t.vendor} ${t.device_type}${t.runtime ? " · " + t.runtime : ""}`)));
  }));
  renderTools(); renderManual();

  const status = el("div");
  const startBtn = el("button", { class: "btn primary", onclick: async () => {
    if (!selTargets.size) return toast("Choose at least one target.");
    startBtn.disabled = true;
    try {
      const res = await call("start_run", cfg, [...selTargets], [...selTools]);
      watchRun(res.session, status);
    } catch (e) { /* toast shown */ } finally { startBtn.disabled = false; }
  } }, "Start");

  main().replaceChildren(
    el("h1", {}, "Run"),
    el("p", { class: "sub" }, "Launch a TornadoVM application under the selected tools. Several targets = device comparison (runs one after another)."),
    el("div", { class: "split" },
      el("div", {},
        el("div", { class: "card" }, el("h3", {}, "Targets"), targetBox,
          el("p", { class: "small muted" }, "Plain Java runs the app without TornadoVM instrumentation, using the baseline arguments below.")),
        el("div", { class: "card", style: "margin-top:12px" }, el("h3", {}, "Tools"), toolBox, manualBox,
          el("label", { class: "check" }, (() => { const c = el("input", { type: "checkbox", checked: cfg.combine_passes });
            c.addEventListener("change", () => { cfg.combine_passes = c.checked; save(); }); return c; })(),
            el("div", { class: "small" }, "Run vendor profilers in the same launch (less accurate TornadoVM timings)")))),
      el("div", { class: "card" }, el("h3", {}, "Application"),
        el("div", { class: "form-grid" }, field("Name", text("name")), field("Launch mode", mode)),
        modeFields,
        el("div", { class: "form-grid" },
          field("Application arguments", list("app_args", "1024 --iterations 10"), "Use {device} to pass the device id"),
          field("Argument style", argsStyle)),
        field("Tasks to place on the target device", list("device_tasks", "s0.t0 s0.t1"),
          "graph.task names; adds -D<graph.task>.device=<driver:device>. Leave empty if the app selects the device itself."),
        field("JVM options", list("jvm_options", "-Xmx8g")),
        field("Baseline (plain Java) extra arguments", list("baseline_args", "--sequential")),
        field("Working directory", pathInput(cfg.working_dir, "folder", (v) => { cfg.working_dir = v; save(); })),
        el("div", { class: "row" }, startBtn))),
    el("h2", {}, "Progress"), status);

  if (sessionId) watchRun(sessionId, status);
}

function watchRun(sessionId, container) {
  if (state.polling) clearInterval(state.polling);
  const log = el("div", { class: "log" });
  const head = el("div", { class: "row" });
  container.replaceChildren(head, log);
  const tick = async () => {
    let res;
    try { res = await call("run_status", sessionId); } catch (e) { clearInterval(state.polling); return; }
    const s = res.session;
    const cancel = res.running ? el("button", { class: "btn danger", onclick: () => call("cancel_run", sessionId) }, "Cancel") : null;
    head.replaceChildren(el("strong", {}, s.name), badge(s.status), cancel,
      !res.running ? el("button", { class: "btn", onclick: () => go(s.kind === "comparison" ? "compare" : "sessions", s.id) },
        s.kind === "comparison" ? "Open comparison" : "Open session") : null,
      res.children.length ? el("span", { class: "small muted" }, res.children.map((c) => `${c.target.label}: ${c.status}`).join(" · ")) : null);
    const atBottom = log.scrollTop + log.clientHeight >= log.scrollHeight - 20;
    log.textContent = (res.log.length ? res.log.join("\n") : "") + (s.message ? `\n${s.message}` : "");
    if (atBottom) log.scrollTop = log.scrollHeight;
    if (!res.running) { clearInterval(state.polling); state.polling = null; }
  };
  tick();
  state.polling = setInterval(tick, 1000);
}

// ---------- Sessions --------------------------------------------------------------------------

async function viewSessions(selected) {
  const res = await call("list_sessions");
  const detail = el("div");
  const items = res.sessions.filter((s) => !s.parent);
  const listBox = el("div", { class: "card", style: "padding:0" }, items.length ? items.map((s) =>
    el("div", { class: "list-item", onclick: () => showSession(s.id, detail) },
      el("div", {}, el("div", {}, s.name), el("div", { class: "small muted" }, `${s.created} · ${s.kind}`)),
      badge(s.status))) : el("div", { class: "empty" }, "No sessions yet. Start one on the Run page or import a file."));
  main().replaceChildren(
    el("div", { class: "row", style: "justify-content:space-between" },
      el("div", {}, el("h1", {}, "Sessions"), el("p", { class: "sub" }, `Stored in ${res.folder}`)),
      el("div", { class: "row" },
        el("button", { class: "btn", onclick: async () => {
          const p = await call("choose_path", "file");
          if (p.path) { const r = await call("import_into_session", p.path); go("sessions", r.session); }
        } }, "Import file…"))),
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
          if (p.path) { const r = await call("export_session", id, p.path); toast(`Exported to ${r.path}`, "info"); } } }, "Export…"),
        el("button", { class: "btn danger", onclick: async () => { if (confirm("Delete this session and its files?")) {
          await call("delete_session", id); state.selectedSession = null; go("sessions"); } } }, "Delete"))) },
  ];
  if (sum["tornado-profiler"] && sum["tornado-profiler"].metrics) sections.push({ label: "TornadoVM", render: () => el("div", {},
    el("dl", { class: "kv" }, Object.entries(sum["tornado-profiler"].metrics).flatMap(([k, v]) =>
      [el("dt", {}, k), el("dd", {}, k.endsWith("_time") ? fmtNs(v) : fmt(v, 0))])),
    el("div", { class: "row", style: "margin:12px 0" },
      el("button", { class: "btn", onclick: () => go("pulse", { session: id }) }, "Open in TornadoPulse"),
      sum["tornado-bytecodes"] ? el("button", { class: "btn", onclick: () => go("viz", { session: id }) }, "Open in TornadoViz") : null),
    table(sum["tornado-profiler"].kernels, [{ key: "name", label: "Task" }, { key: "method", label: "Java method" },
      { key: "device", label: "Device" }, { key: "time_ns", label: "Kernel time", render: (r) => fmtNs(r.time_ns) }])) });
  const host = ["jfr", "async-profiler", "vtune", "uprof", "perf"].filter((t) => sum[t] && sum[t].hot_methods && sum[t].hot_methods.length);
  if (host.length || res.figures.flame) sections.push({ label: "Java / host", render: () => el("div", {},
    sum.jfr && sum.jfr.metrics ? el("dl", { class: "kv" }, Object.entries(sum.jfr.metrics).flatMap(([k, v]) =>
      [el("dt", {}, k), el("dd", {}, fmt(v))])) : null,
    ...host.map((t) => el("div", {}, el("h3", { style: "margin-top:14px" }, `Hot methods — ${t}`),
      table(sum[t].hot_methods, [{ key: "method", label: "Method" },
        { key: "share", label: "Share", render: (r) => `${fmt(100 * (r.share || 0), 1)} %` }]))),
    res.figures.flame ? plot(res.figures.flame, 600) : null) });
  const dev = ["nsight-systems", "vtune", "rocprofv3"].filter((t) => sum[t] && sum[t].kernels && sum[t].kernels.length);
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
  const notes = Object.entries(sum).flatMap(([t, v]) => (v.notes || []).map((n) => `${t}: ${n}`));
  container.replaceChildren(el("div", { class: "card" },
    el("div", { class: "row", style: "justify-content:space-between" }, el("h3", {}, s.name), badge(s.status)),
    notes.length ? el("ul", { class: "small muted" }, notes.map((n) => el("li", {}, n))) : null,
    tabs(sections)));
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
        el("div", { class: "small muted" }, `${s.created} · ${s.kind}${s.parent ? " (part of a comparison)" : ""}`)));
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
        el("div", { class: "card" }, plot(r.figures.wall)), el("div", { class: "card" }, plot(r.figures.breakdown))));
  }
  main().replaceChildren(el("h1", {}, "Compare devices"),
    el("p", { class: "sub" }, "The same Java application on plain Java, the multi-core CPU and each GPU: where should it run, and why?"),
    el("div", { class: "split" }, picker, out));
  render();
}

// ---------- TornadoPulse ----------------------------------------------------------------------

async function viewPulse(arg) {
  const src = state.pulse || {};
  if (arg && arg.session) { src.session = arg.session; src.path = ""; }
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
    src.path = r.path; src.session = "";
    const graph = el("select", {}, r.graphs.map((g) => el("option", { value: g, selected: g === r.graph }, g)));
    graph.addEventListener("change", () => { src.graph = graph.value; load(); });
    const u = r.unit;
    body.replaceChildren(
      el("p", { class: "small muted mono" }, r.path),
      el("div", { class: "grid" }, Object.entries(r.totals).map(([k, v]) => el("div", { class: "card tight" },
        el("div", { class: "small muted" }, k.replace(/_/g, " ")),
        el("div", { style: "font-size:18px;font-weight:600" }, k.endsWith("_time") ? `${fmt(v, 3)} ${u}` : fmt(v, 0))))),
      el("p", { class: "small muted" }, `Devices: ${r.devices.join(", ") || "n/a"} · Backends: ${r.backends.join(", ") || "n/a"}`),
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
          if (p.path) { src.path = p.path; src.session = ""; src.graph = ""; load(); } } }, "Open log…"))),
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
      "Open a TornadoVM bytecode log (output of a run with --printBytecodes).")); return; }
    body.replaceChildren(el("div", { class: "loading" }, "Analyzing…"));
    const r = await call("viz_view", src.path || "", src.session || "", theme());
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
                  tool_paths: { ...s.tool_paths } };
  main().replaceChildren(
    el("h1", {}, "Settings"),
    el("p", { class: "sub" }, "Leave a field empty to use automatic detection (environment variables, PATH and standard install folders)."),
    el("div", { class: "card" },
      field("TornadoVM SDK folder", pathInput(draft.tornado_sdk, "folder", (v) => { draft.tornado_sdk = v; }), "Default: $TORNADO_SDK or `tornado` on PATH"),
      field("JDK home", pathInput(draft.java_home, "folder", (v) => { draft.java_home = v; }), "Default: $JAVA_HOME or `java` on PATH"),
      field("Sessions folder", pathInput(draft.sessions_dir, "folder", (v) => { draft.sessions_dir = v; }), `Default: ${s.sessions_path}`)),
    el("h2", {}, "Tool locations"),
    el("div", { class: "card" }, res.tools.map((t) => field(t.name, pathInput(draft.tool_paths[t.id], "folder",
      (v) => { if (v) draft.tool_paths[t.id] = v; else delete draft.tool_paths[t.id]; }), "Executable or install folder"))),
    el("div", { class: "row", style: "margin-top:14px" }, el("button", { class: "btn primary", onclick: async () => {
      state.system = await call("save_settings", draft); toast("Saved. System re-scanned.", "info"); } }, "Save and re-scan")));
}

// ---------- boot ------------------------------------------------------------------------------

function boot() {
  document.querySelectorAll("#nav button").forEach((b) => b.addEventListener("click", () => go(b.dataset.view)));
  document.getElementById("foot").textContent = "Apache-2.0 · runs locally, no server";
  // Deep link from the command line (e.g. TornadoInsight): index.html#sessions=<id>
  const m = /^#(sessions|compare)=([\w.-]+)$/.exec(location.hash);
  if (m) go(m[1], m[2]); else go("system");
}
if (window.pywebview && window.pywebview.api) boot();
else window.addEventListener("pywebviewready", boot, { once: true });
