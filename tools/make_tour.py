#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Record the animated tour (docs/images/toolkit-tour.gif) from the real UI.

The app runs in Chromium against a *simulated* TornadoVM machine (the fake launcher and fake
application from the test suite), so the tour can be rebuilt anywhere, without a GPU. Every frame
says so. Developer tool: needs Playwright (with Chromium) and Pillow, which are not shipped.

    PW_CHROMIUM=/path/to/chrome python tools/make_tour.py [--out docs/images/toolkit-tour.gif]
"""
from __future__ import annotations

import argparse
import json
import os
import shlex
import shutil
import socket
import sys
import tempfile
import time
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont
from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parents[1]
DATA = ROOT / "packages" / "tornado-perf-core" / "tests" / "data"
FONT = "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"
FONT_BOLD = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"
WIDTH, HEIGHT = 1400, 860
OUT_WIDTH = 1120

BRIDGE = """
window.pywebview = { api: new Proxy({}, { get: (_, name) => (...args) =>
    window.__pyapi(name, JSON.stringify(args)).then((r) => JSON.parse(r)) }) };
window.addEventListener('DOMContentLoaded', () => setTimeout(() =>
    window.dispatchEvent(new Event('pywebviewready')), 0));
try { localStorage.setItem('theme', 'dark'); } catch (e) {}
"""


def font(size: int, bold: bool = False):
    path = FONT_BOLD if bold else FONT
    return ImageFont.truetype(path, size) if Path(path).exists() else ImageFont.load_default()


def caption(png: Path, title: str, text: str) -> Image.Image:
    img = Image.open(png).convert("RGB")
    band = 92
    canvas = Image.new("RGB", (img.width, img.height + band), "#514066")
    canvas.paste(img, (0, 0))
    draw = ImageDraw.Draw(canvas)
    draw.text((28, img.height + 14), title, fill="#FFFFFF", font=font(30, bold=True))
    draw.text((28, img.height + 54), text, fill="#D9CEDE", font=font(21))
    tag = "Demo · simulated devices"
    w = draw.textlength(tag, font=font(17))
    draw.rounded_rectangle((img.width - w - 40, img.height + 14, img.width - 16, img.height + 44), radius=12,
                           fill="#8A7CA8")
    draw.text((img.width - w - 28, img.height + 18), tag, fill="#17151A", font=font(17))
    scale = OUT_WIDTH / canvas.width
    return canvas.resize((OUT_WIDTH, int(canvas.height * scale)), Image.LANCZOS)


def wait_done(api, session_id: str, timeout: float = 120) -> None:
    end = time.time() + timeout
    while time.time() < end:
        status = api.run_status(session_id)
        if not status.get("running"):
            return
        time.sleep(0.3)
    raise TimeoutError(session_id)


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", type=Path, default=ROOT / "docs" / "images" / "toolkit-tour.gif")
    parser.add_argument("--frame-ms", type=int, default=3200)
    args = parser.parse_args()

    sys.path.insert(0, str(ROOT / "app" / "src"))
    from tornadovm_perf_toolkit.api import Api
    from tornadovm_perf_toolkit.main import prepare_web_dir

    tmp = Path(tempfile.mkdtemp(prefix="tour-"))
    sdk = tmp / "sdk"
    (sdk / "bin").mkdir(parents=True)
    for name in ("devices_mixed.txt", "bytecodes.txt"):
        shutil.copy(DATA / name, sdk / "bin" / name)
    shutil.copy(DATA / "fake_tornado.py", sdk / "bin" / "tornado.py")
    os.environ.pop("TORNADO_SDK", None)
    settings = tmp / "settings.json"
    settings.write_text(json.dumps({"tornado_sdk": str(sdk), "sessions_dir": str(tmp / "sessions")}))
    api = Api(settings)
    web = prepare_web_dir(tmp / "web")
    shots = tmp / "shots"
    shots.mkdir()
    frames: list[Image.Image] = []

    with sync_playwright() as p:
        exe = os.environ.get("PW_CHROMIUM")
        browser = p.chromium.launch(executable_path=exe) if exe else p.chromium.launch()
        page = browser.new_page(viewport={"width": WIDTH, "height": HEIGHT}, device_scale_factor=1)
        page.expose_function("__pyapi", lambda n, a: json.dumps(getattr(api, n)(*json.loads(a)), default=str))
        page.add_init_script(BRIDGE)
        page.goto((web / "index.html").as_uri())

        def go(view: str, arg=None, wait_text: str | None = None, settle: float = 1.2):
            page.evaluate("([v, a]) => go(v, a)", [view, arg])
            if wait_text:
                page.get_by_text(wait_text).first.wait_for(timeout=30_000)
            time.sleep(settle)

        def shot(title: str, text: str, scroll_to: str | None = None):
            if scroll_to:
                page.get_by_text(scroll_to).first.scroll_into_view_if_needed()
                page.evaluate("document.getElementById('main').scrollBy(0, -80)")
                time.sleep(0.6)
            path = shots / f"{len(frames):02d}.png"
            page.screenshot(path=str(path))
            frames.append(caption(path, title, text))
            print(f"frame {len(frames)}: {title}")

        # 1-5: My apps -> jitLLM (a stand-in launcher with jitLLM's arguments, graphs and metrics)
        llm_home = tmp / "repositories" / "jitLLM"
        llm_home.mkdir(parents=True)
        launcher = llm_home / "jitllm"
        launcher.write_text(f"#!/bin/sh\nexec {shlex.quote(sys.executable)} {shlex.quote(str(DATA / 'fake_jitllm.py'))} \"$@\"\n")
        launcher.chmod(0o755)
        (tmp / "models").mkdir()
        model = tmp / "models" / "Llama-3.2-1B-Instruct-Q8_0.gguf"
        model.write_bytes(b"GGUF")
        llm_values = {"home": str(llm_home), "model": str(model), "max_new_tokens": "48",
                      "prompt": "Explain in three sentences how a GPU runs a matrix multiplication."}
        api.save_app_values("jitllm", llm_values)
        llm = api.record_app("jitllm", "overview", llm_values)["session"]
        wait_done(api, llm)
        # 1-4: the cycle; 1 · Java profiling of a plain Java program (no TornadoVM)
        go("home", wait_text="Profile, accelerate, profile again")
        shot("Home · the development cycle", "1 · Java profiling finds what to accelerate; 2 · TornadoVM profiling analyzes the accelerated code.")
        go("java", {"kind": "code"}, wait_text="Runs on the JVM")
        shot("1 · Java profiling", "Your plain Java program with JFR and async-profiler: no TornadoVM, no GPU needed.")
        classes = tmp / "java-classes"
        if shutil.which("javac"):
            import subprocess
            subprocess.run(["javac", "-d", str(classes), str(DATA / "Busy.java")], check=True)
            jcfg = {"name": "image-filter", "mode": "classpath", "classpath": str(classes), "main_class": "Busy",
                    "app_args": ["4000"], "launcher": "plain", "repetitions": 1}
            jrun = api.start_run(jcfg, ["java"], ["jfr"])["session"]
            wait_done(api, jrun, timeout=120)
            go("sessions", jrun, wait_text="Hot spots", settle=1.5)
            shot("Hot spots", "Where the plain Java program spends its time: your code's methods, native code, GC, JIT.")
            page.get_by_role("button", name="Findings").click()
            page.locator(".finding").first.wait_for()
            time.sleep(0.8)
            shot("Candidate for TornadoVM", "The hot method to port, a TaskGraph sketch, 'Copy for TornadoInsight', and Run next → TornadoVM profiling.")

        # 5-9: 2 · TornadoVM profiling: My apps -> jitLLM
        go("tornado", wait_text="My apps")
        shot("2 · TornadoVM profiling", "My apps (jitLLM, ...) recorded the way each one needs, or your TornadoVM program with a goal.")
        go("app", "jitllm", wait_text="Recordings")
        shot("jitLLM", "Settings found for you (jitLLM folder, model in ~/models), a depth, and Record. Uses jitLLM's own switches.")
        go("sessions", llm, wait_text="Phases (TornadoVM device time)", settle=2.0)
        shot("Inside the run", "jitLLM's own numbers (prefill/decode tok/s, JIT, weights upload) and device time per phase.")
        page.evaluate("document.querySelector('.plot').scrollIntoView({block: 'start'})")
        page.evaluate("document.getElementById('main').scrollBy(0, -20)")
        time.sleep(0.8)
        shot("Inside the run · per token", "Device time per token (the first one compiles the kernels), then the task graphs: layer_*, logits ...")
        detailed = api.record_app("jitllm", "detailed", llm_values)["session"]
        wait_done(api, detailed)
        go("viz", {"session": detailed}, wait_text="Memory timeline", settle=1.0)
        page.get_by_role("button", name="Memory usage").click()
        time.sleep(1.5)
        shot("Detailed → TornadoViz", "Depth 'Detailed' adds the bytecode log: every allocation, transfer and launch, in TornadoViz.")

        # your TornadoVM program: goals, System
        project = api.create_example_project()["project"]
        go("tornado", {"kind": "code", "project": project["id"], "goal": "devices"}, wait_text="Start comparison")
        page.evaluate("document.querySelector('.goal.active').scrollIntoView({block: 'center'})")
        time.sleep(0.6)
        shot("Your TornadoVM program", "What → where (this machine or a GPU server) → goal → details. 'Copy as command' too.")
        go("system", wait_text="Execution targets")
        shot("System", "TornadoVM backends and devices on this machine, and which profiler works with which device.")

        # 4-5: comparison over devices
        # a larger input, so the GPU wins (as with real MatMul at this size)
        cfg = {**project["config"], "repetitions": 1, "warmup_runs": 0, "app_args": ["--size", "2048"],
               "device_tasks": ["s0.t0"]}
        cmp_id = api.start_run(cfg, ["ptx:2:0", "opencl:1:1", "java"], ["tornado-profiler", "tornado-bytecodes"])["session"]
        wait_done(api, cmp_id)
        go("compare", cmp_id, wait_text="Findings per device", settle=2.0)
        shot("Compare devices", "Plain Java vs. multi-core CPU vs. GPU: wall time, speedup and where TornadoVM time goes.")
        shot("Findings per device", "Ranked findings with evidence and a concrete fix for every device.",
             scroll_to="Findings per device")

        # 6-8: one run: findings, TornadoVM tab, before/after
        child = api.get_comparison([cmp_id])["rows"][0]["session"]
        go("sessions", child, wait_text="Overview")
        page.get_by_role("button", name="Findings").click()
        page.locator(".finding").first.wait_for()
        time.sleep(0.8)
        shot("Findings", "Each finding: impact, fix, Java snippet, 'Run next' with the suggested goal, 'Copy for TornadoInsight'.")
        page.get_by_role("button", name="TornadoVM", exact=True).click()
        time.sleep(0.8)
        shot("TornadoVM data", "Per task: kernel, copy-in/out, dispatch and compile time, with the Java method behind it.")
        api.set_baseline(child)
        rerun = api.rerun(child)["session"]
        wait_done(api, rerun)
        go("sessions", rerun, wait_text="Overview")
        page.get_by_role("button", name="Before/after").click()
        page.get_by_text("Kernel time per task").wait_for(timeout=30_000)
        time.sleep(0.8)
        shot("Baseline → Before/after", "Pin a good run as the baseline; every re-run after a change shows what got better or worse.")

        # 9: size sweep
        sweep_cfg = {**cfg, "app_args": ["--size", "{size}"], "baseline_args": ["--sequential"], "device_tasks": ["compute.mxm"]}
        sweep = api.start_sweep(sweep_cfg, ["java", "ptx:2:0", "opencl:1:1"], ["tornado-profiler"],
                                {"parameter": "size", "values": "64, 256, 1024", "where": "arg"})["session"]
        wait_done(api, sweep, timeout=300)
        go("sweeps", sweep, wait_text="Wall time by size", settle=2.0)
        shot("Sweeps", "From which input size does the GPU beat the CPU and plain Java? The crossover point.")

        # 10-11: trace a server with a workload
        port = free_port()
        proj = tmp / "my-llm-server"
        proj.mkdir()
        (proj / "start-server.sh").write_text(  # stands for the user's own start script
            f"#!/bin/sh\nexec {shlex.quote(sys.executable)} {shlex.quote(str(DATA / 'fake_app.py'))} server \"$2\"\n")
        (proj / "send-requests.sh").write_text(
            f"#!/bin/sh\nfor i in 1 2 3 4 5 6; do {shlex.quote(sys.executable)} -c "
            f"\"import urllib.request as u; u.urlopen('http://127.0.0.1:$1/work').read()\"; done\n")
        for script in proj.glob("*.sh"):
            script.chmod(0o755)
        trace_cfg = {"name": "llm-server", "command": f"./start-server.sh --port {port}", "working_dir": str(proj),
                     "sources": ["tornado-profiler", "tornado-bytecodes", "jfr"], "ready": "url",
                     "ready_value": f"http://127.0.0.1:{port}/", "workload": f"./send-requests.sh {port}",
                     "stop": "after-workload", "ready_timeout_s": 60}
        page.evaluate("(c) => localStorage.setItem('traceConfig', JSON.stringify(c))", trace_cfg)
        tr = api.start_trace(trace_cfg)["session"]
        go("profile", {"kind": "app", "goal": "breakdown", "watch": tr}, wait_text="Copy from a running app…", settle=0.5)
        wait_done(api, tr)
        time.sleep(1.5)
        shot("An application", "Your own start command, unchanged: the profiler is injected; ready check, workload, clean stop.",
             scroll_to="Progress")
        go("sessions", tr, wait_text="Overview")
        page.get_by_role("button", name="Findings").click()
        page.locator(".finding").first.wait_for()
        time.sleep(0.8)
        shot("Trace session", "The device is detected from the profiler data; findings, re-run and before/after as usual.")

        # 12-13: results grouped by project and application; a running JVM
        go("sessions", rerun, wait_text="Overview")
        shot("Results", "Sessions grouped by project and by traced application; findings, before/after and re-run on each.")
        go("profile", {"kind": "jvm"}, wait_text="Find running JVMs", settle=2.0)
        shot("1 · Java profiling · a running JVM", "Attach JFR and async-profiler to a JVM that is already running: hot methods, GC, threads.")

        # 13-14: analyzers with the bundled sample data
        ex = api.examples()
        page.evaluate("(p) => { state.pulse = { path: p }; }", ex["profile"])
        go("pulse", wait_text="Execution breakdown", settle=1.0)
        page.get_by_role("button", name="Execution breakdown").click()
        time.sleep(1.5)
        shot("TornadoPulse", "TornadoVM profiler logs: time per task graph and component, first vs. warm, transfers.")
        page.evaluate("(p) => { state.viz = { path: p }; }", ex["bytecodes"])
        go("viz", wait_text="Memory timeline", settle=1.0)
        page.get_by_role("button", name="Task graphs").click()
        time.sleep(1.5)
        shot("TornadoViz", "Any bytecode log: task-graph dependencies, memory over time, object flow.")

        # 15: light theme
        page.locator("#theme-switch button[data-theme='light']").click()
        go("compare", cmp_id, wait_text="Findings per device", settle=2.0)
        shot("Light and dark themes", "The TornadoVM palette in both themes; Auto follows the operating system.")
        browser.close()

    args.out.parent.mkdir(parents=True, exist_ok=True)
    paletted = [f.quantize(colors=200, method=Image.Quantize.MEDIANCUT, dither=Image.Dither.NONE) for f in frames]
    paletted[0].save(args.out, save_all=True, append_images=paletted[1:], duration=args.frame_ms, loop=0,
                     optimize=True, disposal=1)
    print(f"{args.out} ({args.out.stat().st_size / 1e6:.1f} MB, {len(frames)} frames)")
    shutil.rmtree(tmp, ignore_errors=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
