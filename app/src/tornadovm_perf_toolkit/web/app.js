// SPDX-License-Identifier: Apache-2.0
// TornadoVM Performance Toolkit UI. Talks to Python only through window.pywebview.api.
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
  go(state.view, state.viewArg);  // charts are themed on the Python side: redraw
}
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

const views = { start: viewStart, system: viewSystem, run: viewRun, sessions: viewSessions, compare: viewCompare,
                sweeps: viewSweeps, attach: viewAttach, trace: viewTrace,
                pulse: viewPulse, viz: viewViz, settings: viewSettings };

function go(view, arg) {
  state.view = view;
  state.viewArg = arg;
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

// ---------- Get started -----------------------------------------------------------------------

async function viewStart() {
  try { localStorage.setItem("seenStart", "1"); } catch (e) { /* ignore */ }
  const sys = await system();
  const tv = sys.environment.tornado;
  const ready = (id) => (sys.tools.find((c) => c.id === id) || {}).state;
  const vendor = sys.tools.filter((c) => c.layer === "device" && (c.state === "ready" || c.state === "partial")).map((c) => c.name);
  const step = (title, body, ...buttons) => el("li", {}, el("div", {}, el("h3", {}, title), el("p", { class: "muted" }, body),
    el("div", { class: "row" }, ...buttons)));
  const openSample = async (view) => { const ex = await call("examples");
    if (view === "pulse") { state.pulse = { path: ex.profile }; go("pulse"); } else { state.viz = { path: ex.bytecodes }; go("viz"); } };
  main().replaceChildren(
    el("h1", {}, "Get started"),
    el("p", { class: "sub" }, "The everyday loop: measure → find the bottleneck → change the code → re-run → compare. "
      + "Follow the steps with the bundled MatMul example, or with your own project."),
    el("div", { class: "card", style: "margin-bottom:16px" }, el("h3", {}, "This machine"),
      el("dl", { class: "kv" },
        el("dt", {}, "TornadoVM"), el("dd", {}, tv.found ? `${tv.version || "found"} · ${tv.targets.length} device(s): ${tv.backends.join(", ")}` : "not found — set it in Settings"),
        el("dt", {}, "Vendor profilers"), el("dd", {}, vendor.length ? vendor.join(", ") : "none detected (optional)"),
        el("dt", {}, "JFR"), el("dd", {}, ready("jfr") === "ready" ? "available" : "not available"))),
    el("ol", { class: "steps" },
      step("No TornadoVM yet? Look at sample results",
        "Open a recorded TornadoVM profile and bytecode log to see what the analyzers show.",
        el("button", { class: "btn", onclick: () => openSample("pulse") }, "Sample profile in TornadoPulse"),
        el("button", { class: "btn", onclick: () => openSample("viz") }, "Sample bytecodes in TornadoViz")),
      step("Create a project — or trace your own start command",
        "Point to your Maven or Gradle project, a runnable JAR, or start with the MatMul example (it is compiled for you when TornadoVM and a JDK are found). "
          + "Already start your app with a script, a server command or Maven? Trace runs that command as-is with TornadoVM's profiler switched on.",
        el("button", { class: "btn primary", onclick: async () => { const r = await call("create_example_project");
          toast(r.project.notes.join(" "), "info"); go("run", { project: r.project.id }); } }, "Use the MatMul example"),
        el("button", { class: "btn", onclick: () => go("run") }, "My own project"),
        el("button", { class: "btn", onclick: () => go("trace") }, "Trace my start command")),
      step("First run: did it run on the accelerator?",
        "Pick your GPU and the TornadoVM profiler and bytecode log. The session shows the device used, the time breakdown and the tasks; the Findings tab flags a fallback to plain Java.",
        el("button", { class: "btn", onclick: () => go("run") }, "Go to Run")),
      step("Compare devices: where should it run?",
        "Select plain Java, the multi-core CPU and each GPU. The comparison shows speedups, where the time goes on each device, and findings such as “problem too small for the GPU”.",
        el("button", { class: "btn", onclick: () => go("run", { targets: "all" }) }, "Compare all devices")),
      step("Drill down on the best device",
        vendor.length ? `Add ${vendor.join(" or ")} for kernel-level detail, and JFR for the Java side. The Correlation tab joins TornadoVM tasks, device kernels and Java methods.`
          : "Install a vendor profiler (see System) for kernel-level detail; add JFR for the Java side.",
        el("button", { class: "btn", onclick: () => go("system") }, "Profilers on this machine")),
      step("Change the code, re-run, compare",
        "Apply a fix from the Findings tab (with MatMul: change the argument --transfers=every to --transfers=once), press Re-run and open Before/after. “Copy for TornadoInsight” hands a finding to its LLM-assisted code transformation.",
        el("button", { class: "btn", onclick: () => go("sessions") }, "Sessions"))));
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
           working_dir: "", env: {}, timeout_s: 3600, combine_passes: false, tool_options: {},
           repetitions: 1, warmup_runs: 0, project: "", launcher: "tornado", jmh_args: [] };
}

async function viewRun(arg) {
  const sys = await system();
  const sessionId = typeof arg === "string" ? arg : null;
  const opts = typeof arg === "object" && arg ? arg : {};
  const projects = (await call("list_projects")).projects;
  if (opts.project !== undefined) state.projectId = opts.project;
  if (state.projectId === undefined) {
    try { state.projectId = localStorage.getItem("projectId") || ""; } catch (e) { state.projectId = ""; }
  }
  let project = projects.find((p) => p.id === state.projectId) || null;
  if (!project) state.projectId = "";
  if (project) {
    state.runConfig = { ...defaultRunConfig(), ...project.config, project: project.id };
  } else if (!state.runConfig || state.runConfig.project) {
    try { state.runConfig = { ...defaultRunConfig(), ...(JSON.parse(localStorage.getItem("runConfig")) || {}), project: "" }; }
    catch (e) { state.runConfig = defaultRunConfig(); }
  }
  const cfg = state.runConfig;
  const save = () => { try { localStorage.setItem("runConfig", JSON.stringify(cfg)); localStorage.setItem("projectId", state.projectId); } catch (e) { /* ignore */ } };
  const text = (key, ph) => { const i = el("input", { type: "text", value: cfg[key] || "", placeholder: ph || "" });
    i.addEventListener("input", () => { cfg[key] = i.value; save(); }); return i; };
  const list = (key, ph) => { const i = el("input", { type: "text", value: joinArgs(cfg[key]), placeholder: ph || "" });
    i.addEventListener("input", () => { cfg[key] = splitArgs(i.value); save(); }); return i; };
  const num = (key, min) => { const i = el("input", { type: "text", inputmode: "numeric", value: String(cfg[key] ?? min) });
    i.addEventListener("input", () => { const v = parseInt(i.value, 10); cfg[key] = Number.isFinite(v) && v >= min ? v : min; save(); }); return i; };

  // --- project picker ---
  const pick = el("select", {}, el("option", { value: "" }, "— no project (ad-hoc run) —"),
    projects.map((p) => el("option", { value: p.id, selected: p.id === state.projectId }, `${p.name} (${p.source})`)));
  pick.addEventListener("change", () => { state.projectId = pick.value; try { localStorage.setItem("projectId", pick.value); } catch (e) { /* ignore */ } go("run"); });
  const createFrom = async (kind) => {
    const p = await call("choose_path", kind);
    if (!p.path) return;
    toast("Reading the project (Maven/Gradle may take a moment)…", "info");
    const res = await call("create_project", p.path);
    state.projectId = res.project.id; go("run");
  };
  const projectCard = el("div", { class: "card", style: "margin-bottom:12px" },
    el("div", { class: "row", style: "justify-content:space-between" }, el("h3", {}, "Project"),
      el("div", { class: "row" },
        el("button", { class: "btn", onclick: () => createFrom("folder") }, "New from folder…"),
        el("button", { class: "btn", onclick: () => createFrom("file") }, "New from JAR…"),
        el("button", { class: "btn", onclick: async () => { const r = await call("create_example_project");
          state.projectId = r.project.id; go("run"); } }, "MatMul example"))),
    pick,
    project ? el("div", { class: "small muted", style: "margin-top:6px" },
      `${project.source} project${project.folder ? " · " + project.folder : ""}`,
      project.notes.length ? el("ul", {}, project.notes.map((n) => el("li", {}, n))) : null,
      el("div", { class: "row", style: "margin-top:6px" },
        el("button", { class: "btn", onclick: () => go("sessions", { project: project.id }) }, "History"),
        el("button", { class: "btn danger", onclick: async () => { if (confirm("Delete this project? Its sessions are kept.")) {
          await call("delete_project", project.id); state.projectId = ""; go("run"); } } }, "Delete project"))) : null);

  const modeFields = el("div");
  const renderMode = () => {
    const m = cfg.mode;
    const mainSel = project && project.main_classes.length > 1 ? (() => {
      const sel = el("select", {}, project.main_classes.map((c) => el("option", { value: c, selected: c === cfg.main_class }, c)));
      sel.addEventListener("change", () => { cfg.main_class = sel.value; save(); }); return sel; })() : text("main_class", "com.example.Main");
    modeFields.replaceChildren(
      m === "classpath" ? el("div", { class: "form-grid" }, field("Classpath", text("classpath", "app.jar:lib/*")),
        field("Main class", mainSel)) : null,
      m === "jar" ? field("JAR file", pathInput(cfg.jar, "file", (v) => { cfg.jar = v; save(); })) : null,
      m === "module" ? field("Module/main class", text("module", "tornado.examples/uk.ac...MatrixMultiplication2D")) : null,
      m === "command" ? field("Command", text("command", "./run.sh {tornado_flags} --device {device}"),
        "Placeholders: {tornado_flags} {jvm_options} {device} {args}") : null,
      m === "jmh" ? el("div", {}, field("Benchmarks JAR (JMH)", pathInput(cfg.jar, "file", (v) => { cfg.jar = v; save(); })),
        field("JMH options", list("jmh_args", "MatMulBenchmark -f 1 -wi 3 -i 5"),
          "Benchmark pattern and JMH options; TornadoVM's flags are passed to the benchmark JVMs")) : null);
  };
  const mode = el("select", {}, ["classpath", "jar", "module", "command", "jmh"].map((m) =>
    el("option", { value: m, selected: cfg.mode === m }, m)));
  mode.addEventListener("change", () => { cfg.mode = mode.value; save(); renderMode(); });
  renderMode();
  const argsStyle = el("select", {}, el("option", { value: "params", selected: cfg.args_style === "params" }, "--params \"…\""),
    el("option", { value: "positional", selected: cfg.args_style === "positional" }, "positional"));
  argsStyle.addEventListener("change", () => { cfg.args_style = argsStyle.value; save(); });
  const launcher = el("select", {}, el("option", { value: "tornado", selected: cfg.launcher !== "java" }, "tornado launcher"),
    el("option", { value: "java", selected: cfg.launcher === "java" }, "plain java + TornadoVM flags"));
  launcher.addEventListener("change", () => { cfg.launcher = launcher.value; save(); });

  // --- sweep ---
  const sw = state.sweepDraft || (state.sweepDraft = { on: false, parameter: "size", values: "128..4096x2", where: "arg", template: "" });
  if (opts.sweep) Object.assign(sw, { on: true }, opts.sweep);
  const swBox = el("div");
  const renderSweep = () => {
    const where = el("select", {}, [["arg", "placeholder in the app arguments"], ["jvm", "JVM option template"],
      ["setting", "run setting"]].map(([v, l]) => el("option", { value: v, selected: sw.where === v }, l)));
    where.addEventListener("change", () => { sw.where = where.value; renderSweep(); });
    const inp = (key, ph) => { const i = el("input", { type: "text", value: sw[key] || "", placeholder: ph });
      i.addEventListener("input", () => { sw[key] = i.value; }); return i; };
    const on = el("input", { type: "checkbox", checked: sw.on });
    on.addEventListener("change", () => { sw.on = on.checked; renderSweep(); updateStart(); });
    swBox.replaceChildren(
      el("label", { class: "check" }, on, el("div", {}, "Sweep a parameter",
        el("div", { class: "small muted" }, "Input sizes find the crossover point where the GPU starts to win; "
          + "other parameters (e.g. a work-group size your app reads) find the best value."))),
      sw.on ? el("div", {},
        el("div", { class: "form-grid" }, field("Parameter", inp("parameter", "size")), field("Values", inp("values", "128..4096x2"),
          "List (128, 256, 512) or range start..end x factor")),
        field("Where", where),
        sw.where === "arg" ? el("p", { class: "small muted" }, `Write {${sw.parameter || "size"}} in the application arguments, e.g. {${sw.parameter || "size"}} 20.`)
          : sw.where === "jvm" ? field("JVM option", inp("template", "-Dmy.option={value}"))
          : field("Setting", (() => { const sel = el("select", {}, ["warmup_runs", "repetitions"].map((v) =>
              el("option", { value: v, selected: sw.template === v }, v))); sw.template = sw.template || "warmup_runs";
              sel.addEventListener("change", () => { sw.template = sel.value; }); return sel; })())) : null);
  };
  renderSweep();

  // --- tasks: learned from earlier runs, or typed ---
  const known = [...new Set([...(project ? project.known_tasks : []), ...(cfg.device_tasks || [])])];
  const taskBox = el("div", {},
    known.length ? el("div", { class: "tag-list" }, known.map((t) => {
      const cb = el("input", { type: "checkbox", checked: (cfg.device_tasks || []).includes(t) });
      cb.addEventListener("change", () => { const set = new Set(cfg.device_tasks || []);
        cb.checked ? set.add(t) : set.delete(t); cfg.device_tasks = [...set]; save(); });
      return el("label", {}, cb, el("span", { class: "mono" }, t)); })) : null,
    el("div", { class: "small muted", style: "margin-top:4px" }, known.length
      ? "Tasks found in earlier runs. Checked tasks get -D<graph.task>.device=<driver:device>."
      : "No tasks known yet: run once with the TornadoVM profiler and they appear here. You can also type graph.task names:"),
    list("device_tasks", "s0.t0 s0.t1"));

  const targets = sys.environment.targets;
  let stored = []; try { stored = JSON.parse(localStorage.getItem("runTargets") || "[]"); } catch (e) { stored = []; }
  const selTargets = new Set(opts.targets === "all" ? targets.filter((t) => t.device_type !== "fpga").map((t) => t.key)
    : stored.filter((k) => targets.some((t) => t.key === k)));
  if (!selTargets.size && targets.length) selTargets.add((targets.find((t) => t.is_default) || targets[0]).key);
  let storedTools = ["tornado-profiler"]; try { storedTools = JSON.parse(localStorage.getItem("runTools") || '["tornado-profiler"]'); } catch (e) { /* ignore */ }
  const selTools = new Set(storedTools);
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
  renderTools(); renderManual(); persistSel();

  const status = el("div");
  const startBtn = el("button", { class: "btn primary", onclick: async () => {
    if (!selTargets.size) return toast("Choose at least one target.");
    startBtn.disabled = true;
    try {
      if (project) {
        const { project: _p, ...config } = cfg;
        await call("save_project", { ...project, config: { ...config, project: project.id } });
      }
      const res = sw.on ? await call("start_sweep", cfg, [...selTargets], [...selTools],
        { parameter: sw.parameter, values: sw.values, where: sw.where, template: sw.template })
        : await call("start_run", cfg, [...selTargets], [...selTools]);
      watchRun(res.session, status);
    } catch (e) { /* toast shown */ } finally { startBtn.disabled = false; }
  } }, "Start");
  const updateStart = () => { startBtn.textContent = sw.on ? "Start sweep" : selTargets.size > 1 ? "Start comparison" : "Start"; };
  updateStart();
  targetBox.addEventListener("change", updateStart);

  main().replaceChildren(
    el("h1", {}, "Run"),
    el("p", { class: "sub" }, "Launch a TornadoVM application under the selected tools. Several targets = device comparison (runs one after another)."),
    projectCard,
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
        field("Start with", launcher, "Plain java uses the JVM flags from `tornado --printJavaFlags` (JMH always does)"),
        el("div", { class: "form-grid" },
          field("Application arguments", list("app_args", "1024 --iterations 10"), "Use {device} to pass the device id"),
          field("Argument style", argsStyle)),
        field("Tasks to place on the target device", taskBox),
        el("div", { class: "form-grid" },
          field("Measured repetitions", num("repetitions", 1), "Wall time is the median; 3–5 shows the noise"),
          field("Warm-up launches", num("warmup_runs", 0), "Not measured")),
        field("JVM options", list("jvm_options", "-Xmx8g")),
        field("Baseline (plain Java) extra arguments", list("baseline_args", "--sequential")),
        field("Working directory", pathInput(cfg.working_dir, "folder", (v) => { cfg.working_dir = v; save(); })),
        el("div", { class: "card", style: "margin:4px 0 12px;background:var(--panel-2)" }, swBox),
        el("div", { class: "row" }, startBtn))),
    el("h2", {}, "Progress"), status,
    attachCard(sys, status));

  if (sessionId) watchRun(sessionId, status);
}

const fmtClock = (ms) => { const s = Math.max(0, Math.floor(ms / 1000));
  return `${String(Math.floor(s / 60)).padStart(2, "0")}:${String(s % 60).padStart(2, "0")}`; };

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
    else {  // finished: show how long it took (sum of its launches, or of a group's runs)
      const passes = [s, ...res.children].flatMap((x) => x.passes || []);
      const total = passes.reduce((n, p) => n + (p.wall_time_s || 0), 0);
      if (total) clock.textContent = `⏱ ${fmtClock(total * 1000)}`;
    }
    const cancel = res.running ? el("button", { class: "btn danger", onclick: () => call("cancel_run", sessionId) }, "Cancel") : null;
    const stopBtn = res.running && s.kind === "trace" ? el("button", { class: "btn primary", title: "Stop the application cleanly and collect what it recorded",
      onclick: () => call("stop_trace", sessionId).then(() => toast("Stopping the application and collecting…", "info")) }, "Stop & collect") : null;
    head.replaceChildren(el("strong", { style: "overflow-wrap:anywhere" }, s.name), badge(s.status), clock, stopBtn, cancel,
      !res.running ? el("button", { class: "btn primary", onclick: () => go(
        s.kind === "comparison" ? "compare" : s.kind === "sweep" ? "sweeps" : "sessions", s.id) },
        s.kind === "comparison" ? "Open comparison" : s.kind === "sweep" ? "Open sweep" : "Open session") : null,
      res.children.length ? el("span", { class: "small muted" }, res.children.map((c) => `${c.target.label}: ${c.status}`).join(" · ")) : null);
    const atBottom = log.scrollTop + log.clientHeight >= log.scrollHeight - 20;
    log.textContent = (res.log.length ? res.log.join("\n") : "") + (s.message ? `\n${s.message}` : "");
    if (atBottom) log.scrollTop = log.scrollHeight;
    if (!res.running) { clearInterval(state.polling); state.polling = null; }
  };
  tick();
  state.polling = setInterval(tick, 1000);
}

function attachCard(sys, status, open = false) {
  const box = el("div");
  const dur = el("input", { type: "text", value: "30", inputmode: "numeric" });
  const tools = new Set(["jfr"]);
  const toolChecks = ["jfr", "async-profiler"].map((t) => {
    const c = sys.tools.find((x) => x.id === t) || { state: "not_installed", name: t };
    const cb = el("input", { type: "checkbox", checked: tools.has(t), disabled: c.state === "not_installed" });
    cb.addEventListener("change", () => { cb.checked ? tools.add(t) : tools.delete(t); });
    return el("label", { class: "check" }, cb, el("span", {}, c.name || t));
  });
  const refresh = async () => {
    box.replaceChildren(el("p", { class: "muted" }, "Looking for running JVMs…"));
    try {
      const r = await call("list_jvms");
      box.replaceChildren(r.jvms.length ? table(r.jvms.map((j) => ({ ...j, act: el("button", { class: "btn", onclick: async () => {
        const res = await call("start_attach", j.pid, j.main, [...tools], parseFloat(dur.value) || 30);
        watchRun(res.session, status); status.scrollIntoView({ behavior: "smooth" }); } }, "Attach") })),
        [{ key: "pid", label: "PID" }, { key: "main", label: "Main class / JAR" },
         { key: "tornado", label: "", render: (j) => (j.tornado ? badge("ready", "TornadoVM") : "") }, { key: "act", label: "" }])
        : el("p", { class: "muted" }, "No running JVMs found."));
    } catch (e) { box.replaceChildren(el("p", { class: "muted" }, e.message)); }
  };
  return el("details", { class: "card", style: "margin-top:16px", open },
    el("summary", {}, el("strong", {}, "Attach to a running JVM"), el("span", { class: "small muted" },
      " — for servers and long jobs: record JFR / async-profiler for a while")),
    el("div", { style: "margin-top:10px" },
      el("div", { class: "form-grid" }, field("Record for (seconds)", dur), field("Tools", el("div", {}, toolChecks))),
      el("button", { class: "btn", onclick: refresh }, "Find running JVMs"), box));
}

// ---------- Trace -----------------------------------------------------------------------------

const TRACE_SOURCES = [
  ["tornado-profiler", "TornadoVM profiler", "Kernel, transfer and dispatch times per task (TornadoPulse). Cheap; keep it on."],
  ["tornado-bytecodes", "TornadoVM bytecode log", "Allocations, transfers and launches (TornadoViz). Grows with every execution: short traces only."],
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
           hint: "The settings reach the JVM the build tool starts (and the build tool's own JVM, which is harmless)." },
  tests: { label: "Tests", fill: { command: "mvn -q test -Dtest=MyTornadoTest", ready: "none", workload: "", stop: "exit",
           sources: ["tornado-profiler", "jfr"] }, hint: "Profiles TornadoVM code under your tests (forked test JVMs included)." },
};

function defaultTrace() {
  return { name: "my-trace", command: "", shell: false, working_dir: "", sources: ["tornado-profiler", "jfr"], ready: "none",
           ready_value: "", ready_timeout_s: 300, workload: "", stop: "exit", stop_after_s: 60, timeout_s: 3600 };
}

async function viewTrace(arg) {
  let tc;
  try { tc = { ...defaultTrace(), ...(JSON.parse(localStorage.getItem("traceConfig")) || {}) }; } catch (e) { tc = defaultTrace(); }
  const save = () => { try { localStorage.setItem("traceConfig", JSON.stringify(tc)); } catch (e) { /* ignore */ } };
  const status = el("div");
  const form = el("div");
  const copyBox = el("div");
  const showCopy = async () => {
    copyBox.replaceChildren(el("div", { class: "card", style: "margin-bottom:12px" }, el("p", { class: "muted" }, "Looking for running JVMs…")));
    let r;
    try { r = await call("list_jvms"); } catch (e) { copyBox.replaceChildren(); return; }
    copyBox.replaceChildren(el("div", { class: "card", style: "margin-bottom:12px" },
      el("div", { class: "row", style: "justify-content:space-between" }, el("h3", {}, "Copy the start command of a running app"),
        el("button", { class: "btn", onclick: () => copyBox.replaceChildren() }, "Close")),
      el("p", { class: "small muted" }, "For apps that start Java internally (launchers, desktop apps, scripts): the JVM reports the exact "
        + "command it was started with. The toolkit fills in the form; stop the running copy before you trace."),
      r.jvms.length ? table(r.jvms.map((j) => ({ ...j, act: el("button", { class: "btn", onclick: async () => {
        const c = await call("jvm_command", j.pid);
        Object.assign(tc, { command: c.command, working_dir: c.working_dir || tc.working_dir, name: c.name || tc.name, shell: false });
        if (c.ready_url) {
          Object.assign(tc, { ready: "url", ready_value: c.ready_url, stop: tc.workload ? "after-workload" : "manual" });
          // point a workload at the app's own port (e.g. the preset's 8080 -> 11435)
          const base = c.ready_url.replace(/\/$/, "");
          if (tc.workload) tc.workload = tc.workload.replace(/https?:\/\/(127\.0\.0\.1|localhost):\d+/g, base);
        }
        save(); copyBox.replaceChildren(); render();
        toast(["Command copied into the form.", ...c.notes].join(" "), "info"); } }, "Use this command") })),
        [{ key: "pid", label: "PID" }, { key: "main", label: "Main class / JAR" }, { key: "act", label: "" }])
        : el("p", { class: "muted" }, "No running JVMs found.")));
  };
  const render = () => {
    const text = (key, ph, area = false) => { const i = el(area ? "textarea" : "input", area ? { placeholder: ph } : { type: "text", value: tc[key] ?? "", placeholder: ph });
      if (area) i.value = tc[key] ?? ""; i.addEventListener("input", () => { tc[key] = i.value; save(); }); return i; };
    const num = (key) => { const i = el("input", { type: "text", inputmode: "numeric", value: String(tc[key]) });
      i.addEventListener("input", () => { const v = parseFloat(i.value); if (v > 0) { tc[key] = v; save(); } }); return i; };
    const select = (key, options, onChange) => { const sel = el("select", {}, options.map(([v, l]) => el("option", { value: v, selected: tc[key] === v }, l)));
      sel.addEventListener("change", () => { tc[key] = sel.value; save(); if (onChange) onChange(); }); return sel; };
    const sources = el("div", {}, TRACE_SOURCES.map(([id, label, hint]) => {
      const cb = el("input", { type: "checkbox", checked: tc.sources.includes(id) });
      cb.addEventListener("change", () => { tc.sources = cb.checked ? [...new Set([...tc.sources, id])] : tc.sources.filter((x) => x !== id); save(); });
      return el("label", { class: "check" }, cb, el("div", {}, label, el("div", { class: "small muted" }, hint)));
    }));
    const shell = el("input", { type: "checkbox", checked: tc.shell });
    shell.addEventListener("change", () => { tc.shell = shell.checked; save(); });
    form.replaceChildren(
      copyBox,
      el("div", { class: "row", style: "margin-bottom:12px" }, el("span", { class: "small muted" }, "Presets:"),
        Object.entries(TRACE_PRESETS).map(([key, p]) => el("button", { class: "btn", title: p.hint, onclick: () => {
          Object.assign(tc, p.fill); save(); render(); toast(p.hint, "info"); } }, p.label)),
        el("button", { class: "btn primary", title: "Take the full Java command of an application that is running now",
          onclick: () => showCopy() }, "Copy from a running app…")),
      el("div", { class: "split" },
        el("div", { class: "card" }, el("h3", {}, "Record"), sources),
        el("div", { class: "card" },
          el("div", { class: "form-grid" }, field("Name", text("name", "my-trace"), "Traces with the same name form a history (Before/after)")),
          field("Start command", text("command", "the command you normally use, e.g. ./start-server.sh --port 8080", true),
            "Exactly as you would type it; the toolkit adds TornadoVM's settings through JAVA_TOOL_OPTIONS without changing it."),
          el("label", { class: "check" }, shell, el("div", { class: "small" }, "Run through the shell (pipes, &&, environment assignments)")),
          field("Working directory", pathInput(tc.working_dir, "folder", (v) => { tc.working_dir = v; save(); })),
          el("div", { class: "form-grid" },
            field("Ready when", select("ready", [["none", "right away"], ["url", "a URL answers"], ["port", "a port opens"], ["log", "a line appears in the output"]], render)),
            tc.ready !== "none" ? field(tc.ready === "url" ? "URL" : tc.ready === "port" ? "Port ([host:]port)" : "Text or regex", text("ready_value",
              tc.ready === "url" ? "http://127.0.0.1:8080/" : tc.ready === "port" ? "8080" : "Started|listening")) : null),
          field("Workload (optional)", text("workload", "e.g. curl requests in a loop, a load-test script, a client", true),
            "Runs through the shell once the application is ready."),
          el("div", { class: "form-grid" },
            field("Stop", select("stop", [["exit", "when the application exits"], ["after-workload", "after the workload"],
              ["after-time", "after a time"], ["manual", "when I press Stop & collect"]], render)),
            tc.stop === "after-time" ? field("Seconds after ready", num("stop_after_s")) : null),
          el("div", { class: "row" }, el("button", { class: "btn primary", onclick: async () => {
            const r = await call("start_trace", tc); watchRun(r.session, status); } }, "Start trace")))));
  };
  render();

  // --- collect variant ---
  const how = el("div");
  const collectSources = new Set(["tornado-profiler", "jfr"]);
  const collectName = el("input", { type: "text", value: "ide-run" });
  const collectCard = el("details", { class: "card", style: "margin-top:16px" },
    el("summary", {}, el("strong", {}, "Start the application yourself"), el("span", { class: "small muted" },
      " — from IntelliJ, a container or your own terminal; the toolkit collects afterwards")),
    el("div", { style: "margin-top:10px" },
      el("div", { class: "form-grid" }, field("Name", collectName),
        field("Record", el("div", {}, TRACE_SOURCES.map(([id, label]) => {
          const cb = el("input", { type: "checkbox", checked: collectSources.has(id) });
          cb.addEventListener("change", () => { cb.checked ? collectSources.add(id) : collectSources.delete(id); });
          return el("label", { class: "check" }, cb, el("span", {}, label)); })))),
      el("button", { class: "btn", onclick: async () => {
        const r = await call("prepare_collect", collectName.value || "ide-run", [...collectSources]);
        const i = r.instructions;
        const block = (title, value) => el("div", { style: "margin-top:10px" }, el("div", { class: "row", style: "justify-content:space-between" },
          el("strong", { class: "small" }, title), el("button", { class: "btn", onclick: () => navigator.clipboard && navigator.clipboard.writeText(value).then(() => toast("Copied", "info")) }, "Copy")),
          el("pre", { class: "mono", style: "white-space:pre-wrap;background:var(--panel-2);padding:8px;border-radius:6px;margin:4px 0" }, value));
        how.replaceChildren(el("div", { class: "hint" }, "Start your application with one of these, let it run, stop it (so files are written), then press Collect."),
          block("IntelliJ / Eclipse: VM options", i.jvm_options),
          block("macOS / Linux terminal", i.posix_shell),
          block("Windows PowerShell", i.powershell),
          block("Docker run options", i.docker),
          i.needs_output ? block("Send the application's output to this file (bytecode log / kernels)", i.output_file) : null,
          el("div", { class: "row", style: "margin-top:10px" }, el("button", { class: "btn primary", onclick: async () => {
            const f = await call("finish_collect", r.session);
            toast(f.status === "completed" ? "Collected." : f.message, f.status === "completed" ? "info" : "error");
            go("sessions", f.session); } }, "Collect")));
      } }, "Prepare settings"), how));

  const res = await call("list_sessions");
  const traces = res.sessions.filter((x) => x.kind === "trace" && !x.parent).slice(0, 8);
  main().replaceChildren(el("h1", {}, "Trace"),
    el("p", { class: "sub" }, "Profile your application however you start it — a script, java -jar, the tornado launcher, Maven/Gradle, tests or a server. "
      + "The toolkit runs your command with TornadoVM's profiler switched on, optionally waits until it is ready and runs a workload, "
      + "stops it cleanly, and collects TornadoPulse, TornadoViz and JFR data into one session."),
    form, el("h2", {}, "Progress"), status, collectCard,
    traces.length ? el("div", {}, el("h2", {}, "Recent traces"), table(traces, [{ key: "name", label: "Trace" },
      { key: "status", label: "Status", render: (x) => badge(x.status) }, { key: "target", label: "Device" }, { key: "created", label: "Created" }],
      { onRow: (x) => go("sessions", x.id) })) : null);
  if (typeof arg === "string") watchRun(arg, status);
}

// ---------- Attach --------------------------------------------------------------------------

async function viewAttach() {
  const sys = await system();
  const status = el("div");
  const card = attachCard(sys, status, true);
  main().replaceChildren(el("h1", {}, "Attach to a running JVM"),
    el("p", { class: "sub" }, "For servers, long jobs and LLM inference that are already running: record the JVM with JFR "
      + "and/or async-profiler for a while, then see hot methods, GC and JIT in a session. "
      + "TornadoVM's own profiler cannot be switched on in a running JVM; for that, start the app from Run."),
    card, el("h2", {}, "Progress"), status);
  const find = card.querySelector("button");
  if (find) find.click();  // list the JVMs right away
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
          el("button", { class: "btn", onclick: async () => { const x = await call("rerun", id); go("run", x.session); } }, "Re-run"))),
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
    el("p", { class: "sub" }, "Input-size sweeps show from which size each device pays off; parameter sweeps find the best value. Start one on the Run page (“Sweep a parameter”)."),
    el("div", { class: "split" },
      el("div", { class: "card", style: "padding:0" }, sweeps.length ? sweeps.map((s) => el("div", { class: "list-item", onclick: () => pick(s.id) },
        el("div", {}, el("div", {}, s.name), el("div", { class: "small muted" }, s.created)), badge(s.status)))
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
  const listBox = el("div", { class: "card", style: "padding:0" }, items.length ? items.map((s) =>
    el("div", { class: "list-item", onclick: () => showSession(s.id, detail) },
      el("div", {}, el("div", {}, s.name), el("div", { class: "small muted" }, `${s.created} · ${s.kind}`)),
      badge(s.status))) : el("div", { class: "empty" }, "No sessions yet. Start one on the Run page or import a file."));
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
        el("button", { class: "btn", onclick: () => remoteDialog(detail) }, "Fetch from server…"))),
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
          if (p.path) { const r = await call("export_session", id, p.path); toast(`Exported to ${r.path}`, "info"); } } }, "Export…"),
        el("button", { class: "btn", onclick: async () => { const p = await call("choose_path", "save");
          if (p.path) { const r = await call("save_report", id, p.path); toast(`Report saved to ${r.path}`, "info"); } } }, "Save HTML report…"),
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
  if (jfr || host.length || res.figures.flame) sections.push({ label: "Java / host", render: () => el("div", {},
    jfr ? renderJfr() : null,
    ...host.map((t) => methodTable(`Hot methods — ${t}`, "", sum[t].hot_methods)),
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
  if (sum.jmh && sum.jmh.benchmarks) sections.splice(1, 0, { label: "JMH", render: () => table(sum.jmh.benchmarks.map((b) => ({
    ...b, params: Object.entries(b.params || {}).map(([k, v]) => `${k}=${v}`).join(", "),
    result: `${fmt(b.score, 4)} ± ${fmt(b.error, 4)} ${b.unit}` })),
    [{ key: "benchmark", label: "Benchmark" }, { key: "mode", label: "Mode" }, { key: "params", label: "Params" },
     { key: "result", label: "Score" }]) });
  if ((s.kind === "run" || s.kind === "attach" || s.kind === "trace") && s.status !== "running") {
    sections.splice(1, 0, { label: "Findings", render: () => {
      const box = el("div", { class: "loading" }, "Analyzing…");
      call("advise", id).then((a) => box.replaceWith(renderAdvice(a, id))).catch(() => box.remove());
      return box; } });
    sections.splice(2, 0, { label: "Before/after", render: () => {
      const box = el("div", { class: "loading" }, "Comparing with the previous run…");
      call("get_diff", id).then((d) => box.replaceWith(renderDiff(d))).catch(() => box.remove());
      return box; } });
  }
  const notes = Object.entries(sum).flatMap(([t, v]) => (v.notes || []).map((n) => `${t}: ${n}`));
  const rerunBtn = s.kind === "run" || (s.kind === "trace" && s.config.command) ? el("button", { class: "btn primary", onclick: async () => {
    const r = await call("rerun", id); go(s.kind === "trace" ? "trace" : "run", r.session); } }, "Re-run") : null;
  container.replaceChildren(el("div", { class: "card" },
    el("div", { class: "row", style: "justify-content:space-between" }, el("h3", {}, s.name),
      el("div", { class: "row" }, badge(s.status), rerunBtn)),
    notes.length ? el("ul", { class: "small muted" }, notes.map((n) => el("li", {}, n))) : null,
    tabs(sections)));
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
  if (!d.diff) return el("p", { class: "muted" }, "No earlier run of this project on this device yet. Re-run after a change to see before/after.");
  const x = d.diff;
  const cell = (r, k) => (r[k] === null || r[k] === undefined ? "–" : r.unit === "ns" ? fmtNs(r[k]) : `${fmt(r[k], 3)} ${r.unit}`);
  return el("div", {},
    el("p", {}, el("strong", {}, x.summary), el("span", { class: "small muted" }, ` (before: ${d.before.created})`),
      " ", el("button", { class: "btn", onclick: () => go("sessions", d.before.id) }, "Open previous run")),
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
  if (kind === "repetitions") { const r = await call("rerun", sessionId, { repetitions: 5, warmup_runs: 1 }); return go("run", r.session); }
  if (kind === "warmup") { const r = await call("rerun", sessionId, { warmup_runs: 2, repetitions: 3 }); return go("run", r.session); }
  if (kind === "compare-devices") {
    const res = await call("get_session", sessionId, theme());
    return go("run", { project: res.session.project || "", targets: "all" });
  }
  if (kind === "size-sweep") {
    const res = await call("get_session", sessionId, theme());
    return go("run", { project: res.session.project || "", targets: "all",
                       sweep: { on: true, parameter: "size", values: "128..4096x2", where: "arg" } });
  }
  if (kind === "parameter-sweep") {
    const res = await call("get_session", sessionId, theme());
    return go("run", { project: res.session.project || "", sweep: { on: true, parameter: "wg", values: "8, 16, 32, 64, 128, 256", where: "arg" } });
  }
  toast("This experiment is not available yet.", "info");
}

function renderAdvice(advice, sessionId) {
  const runs = advice.runs || [];
  const total = runs.reduce((n, r) => n + r.findings.filter((f) => f.severity !== "info").length, 0);
  const copy = (textValue) => {
    const done = () => toast("Copied: paste it into TornadoInsight's code transformation or an issue.", "info");
    if (navigator.clipboard) navigator.clipboard.writeText(textValue).then(done, () => toast("Copy failed."));
  };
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
  let seen = false; try { seen = localStorage.getItem("seenStart") === "1"; } catch (e) { /* ignore */ }
  if (m) go(m[1], m[2]); else go(seen ? "system" : "start");
}
if (window.pywebview && window.pywebview.api) boot();
else window.addEventListener("pywebviewready", boot, { once: true });
