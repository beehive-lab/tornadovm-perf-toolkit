# SPDX-License-Identifier: Apache-2.0
"""Drive the real UI in Chromium with a stub pywebview bridge that calls the real Python Api.

Skipped when Playwright or a Chromium build is not available. Set PW_CHROMIUM to use a
specific browser binary.
"""
import json
import os
import shlex
import shutil
import subprocess
import sys
import time
from pathlib import Path

import pytest

playwright = pytest.importorskip("playwright.sync_api")

from tornadovm_perf_toolkit.api import Api  # noqa: E402
from tornadovm_perf_toolkit.main import prepare_web_dir  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
CORE_DATA = ROOT / "packages" / "tornado-perf-core" / "tests" / "data"
PULSE_LOG = ROOT / "packages" / "tornadovm-pulse" / "example_logs" / "prof.json"
VIZ_LOG = ROOT / "packages" / "tornadoviz" / "tornadovm_bytecode_examples" / "tvm_bytecodes.txt"

BRIDGE = """
window.pywebview = { api: new Proxy({}, { get: (_, name) => (...args) =>
    window.__pyapi(name, JSON.stringify(args)).then((r) => JSON.parse(r)) }) };
window.addEventListener('DOMContentLoaded', () => setTimeout(() =>
    window.dispatchEvent(new Event('pywebviewready')), 0));
"""


@pytest.fixture
def api(tmp_path, monkeypatch):
    sdk = tmp_path / "sdk"
    (sdk / "bin").mkdir(parents=True)
    for name in ("devices_mixed.txt", "bytecodes.txt"):
        shutil.copy(CORE_DATA / name, sdk / "bin" / name)
    shutil.copy(CORE_DATA / "fake_tornado.py", sdk / "bin" / "tornado.py")
    monkeypatch.delenv("TORNADO_SDK", raising=False)
    settings = tmp_path / "settings.json"
    settings.write_text(json.dumps({"tornado_sdk": str(sdk), "sessions_dir": str(tmp_path / "sessions")}))
    api = Api(settings)
    api._next_path = ""
    monkeypatch.setattr(api, "choose_path", lambda kind="file", title="": {"path": api._next_path})
    return api


@pytest.fixture
def page(api, tmp_path):
    web = prepare_web_dir(tmp_path / "web")
    with playwright.sync_playwright() as p:
        exe = os.environ.get("PW_CHROMIUM")
        try:
            browser = p.chromium.launch(executable_path=exe) if exe else p.chromium.launch()
        except Exception as exc:  # no browser available
            pytest.skip(f"Chromium not available: {exc}")
        context = browser.new_context(viewport={"width": 1400, "height": 900})
        page = context.new_page()
        errors = []
        page.on("pageerror", lambda e: errors.append(str(e)))
        page.on("console", lambda m: errors.append(m.text) if m.type == "error" else None)

        def bridge(name, args):
            return json.dumps(getattr(api, name)(*json.loads(args)), default=str)

        page.expose_function("__pyapi", bridge)
        page.add_init_script(BRIDGE)
        page.goto((web / "index.html").as_uri())
        page.errors = errors
        yield page
        browser.close()


NAV_VIEWS = {"Java profiling": "java", "TornadoVM profiling": "tornado"}


def nav(page, label):
    if label in NAV_VIEWS:  # these buttons also show the stage number
        page.locator(f"#nav button[data-view='{NAV_VIEWS[label]}']").click()
    else:
        page.locator(f"#nav button:text-is('{label}')").click()


HOME = "Profile, accelerate, profile again"


def to_system(page):
    page.get_by_text(HOME).wait_for()
    nav(page, "System")
    page.get_by_text("Execution targets").wait_for()


def new_profile(page, kind, goal):
    """1 · Java profiling (goal 'Java side') or 2 · TornadoVM profiling → What (kind) → Goal."""
    java = goal == "Java side"
    nav(page, "Java profiling" if java else "TornadoVM profiling")
    page.locator(f".segmented button:text-is('{kind}')").click()
    if not java:
        page.locator(".goal", has_text=goal).click()
        page.locator(".goal.active", has_text=goal).wait_for()


def set_program(page, path):
    """The one required field: a .java/.class file, a JAR or a folder."""
    box = page.locator("label.field:has-text('Program') input").first
    box.fill(str(path))
    box.dispatch_event("change")


def test_system_view(page):
    to_system(page)
    assert page.get_by_text("PTX 2:0 · NVIDIA GeForce RTX 3070").count() >= 1
    assert page.locator(".badge.b-not_installed").count() >= 1  # vendor tools absent in CI
    page.screenshot(path=str(Path(os.environ.get("UI_SHOTS", "/tmp")) / "ui-system.png"), full_page=True)
    assert not page.errors, page.errors


def test_run_compare_and_sessions(page, api, tmp_path):
    to_system(page)
    new_profile(page, "Java code", "Which device?")
    (tmp_path / "app-classes").mkdir()
    set_program(page, tmp_path / "app-classes")
    page.locator("label.field:has-text('Main class') input").fill("demo.Main")
    page.locator("label.field:has-text('Tasks to place') input").fill("compute.mxm")
    # "Which device?" selects every device; keep the SPIR-V and PTX GPUs and plain Java
    for other in ("OPENCL 1:0", "OPENCL 1:1", "OPENCL 1:2"):
        box = page.locator(f"label.check:has-text('{other}') input")
        if box.is_checked():
            box.uncheck()
    page.locator("label.check:has-text('PTX 2:0') input").check()
    page.locator("label.check:has-text('Plain Java') input").check()
    page.get_by_role("button", name="Copy as command").click()
    command = page.locator("pre.command").inner_text()
    assert command.startswith("tornado-perf compare --target") and "--goal devices" in command, command
    page.get_by_role("button", name="Start comparison").click()
    page.get_by_role("button", name="Open comparison").wait_for(timeout=60_000)
    page.get_by_role("button", name="Open comparison").click()
    page.get_by_text("Findings per device").wait_for()
    page.screenshot(path=str(Path(os.environ.get("UI_SHOTS", "/tmp")) / "ui-compare.png"), full_page=True)
    assert "Fastest target" in page.inner_text("main"), page.inner_text("main")[:3000]
    page.locator(".plot .main-svg").first.wait_for()
    page.screenshot(path=str(Path(os.environ.get("UI_SHOTS", "/tmp")) / "ui-compare.png"), full_page=True)

    nav(page, "Sessions")
    page.get_by_text("Stored in").wait_for()
    page.get_by_role("button", name="Open comparison").wait_for()
    sessions = api.list_sessions()["sessions"]
    child = next(s for s in sessions if s["parent"] and "PTX" in s["target"])
    page.evaluate(f"go('sessions', '{child['id']}')")
    page.get_by_role("button", name="Correlation").click()
    page.get_by_text("demo.MatMul.matrixMultiplication").first.wait_for()
    page.get_by_role("button", name="TornadoVM", exact=True).click()
    page.get_by_role("button", name="Open in TornadoPulse").wait_for()
    assert not page.errors, page.errors


def test_pulse_and_viz_views(page, api):
    to_system(page)
    api._next_path = str(PULSE_LOG)
    nav(page, "TornadoPulse")
    page.get_by_role("button", name="Open log…").click()
    page.get_by_role("button", name="Execution breakdown").wait_for()
    page.get_by_role("button", name="Execution breakdown").click()
    page.locator(".plot .main-svg").first.wait_for()
    page.get_by_role("button", name="First vs warm").click()
    page.get_by_text("activationUpdate").first.wait_for()
    page.screenshot(path=str(Path(os.environ.get("UI_SHOTS", "/tmp")) / "ui-pulse.png"), full_page=True)
    api._next_path = str(VIZ_LOG)
    nav(page, "TornadoViz")
    page.get_by_role("button", name="Open log…").click()
    page.get_by_role("button", name="Memory timeline").click()
    page.locator(".plot .main-svg").first.wait_for()
    nav(page, "Settings")
    page.get_by_text("Tool locations").wait_for()
    assert not page.errors, page.errors


def test_deep_link_opens_imported_session(page, api):
    to_system(page)
    session = api.import_into_session(str(PULSE_LOG))["session"]
    url = page.url.split("#")[0]
    page.goto("about:blank")
    page.goto(f"{url}#sessions={session}")
    page.get_by_role("button", name="TornadoVM", exact=True).wait_for()
    page.get_by_role("button", name="TornadoVM", exact=True).click()
    page.get_by_role("button", name="Open in TornadoPulse").click()
    page.get_by_role("button", name="Execution breakdown").wait_for()
    assert not page.errors, page.errors


def test_home_example_project_findings_baseline_and_rerun(page, api, monkeypatch):
    # The example runs MatMul.java, compiled for the Java that runs it. The fake TornadoVM here has no
    # tornado-api.jar to compile against (compiling is covered in test_java_file.py), so skip that step.
    from dataclasses import replace
    from tornado_perf_core import launch
    monkeypatch.setattr(launch, "prepare_java_file", lambda cfg, env: replace(
        cfg, mode="classpath", main_class="MatMul", classpath=str(Path(cfg.java_file).parent))
        if getattr(cfg, "mode", "") == "file" else cfg)
    page.get_by_text(HOME).wait_for()
    assert page.locator(".stage-card").count() == 2  # 1 Java profiling, 2 TornadoVM profiling
    page.locator(".stage-card", has_text="TornadoVM profiling").click()
    page.locator(".app-card", has_text="jitLLM").wait_for()  # My apps on the TornadoVM page
    page.locator(".segmented button:text-is('Java code')").click()
    assert page.locator(".goal.active").inner_text().startswith("Quick check")
    page.get_by_role("button", name="MatMul example").click()
    page.get_by_text("manual project").first.wait_for()
    assert Path(page.locator("label.field:has-text('Program') input").first.input_value()).parts[-2:] == ("examples", "matmul")
    assert page.locator(".tag-list input").first.is_checked()  # s0.t0 preselected
    page.locator("label.check:has-text('PTX 2:0') input").check()
    for other in ("SPIRV 0:0", "OPENCL 1:0", "OPENCL 1:1", "OPENCL 1:2", "Plain Java"):
        box = page.locator(f"label.check:has-text('{other}') input")
        if box.is_checked():
            box.uncheck()
    page.locator("details.advanced > summary").click()
    page.locator("label.field:has-text('Measured repetitions') input").fill("2")
    page.get_by_role("button", name="Start", exact=True).click()
    page.get_by_role("button", name="Open session").wait_for(timeout=60_000)
    assert "⏱" in page.locator(".badge[title='Elapsed time']").inner_text()
    page.get_by_role("button", name="Copy", exact=True).click()  # copies the progress output
    page.locator("text=/Output copied|Copy is blocked/").first.wait_for()
    assert "null" not in page.inner_text("main")  # empty slots must not render as text
    page.get_by_role("button", name="Open session").click()
    page.get_by_role("button", name="Findings").click()
    page.locator(".finding").first.wait_for()
    assert page.get_by_role("button", name="Copy for TornadoInsight").count() >= 1
    page.get_by_role("button", name="Before/after").click()
    page.get_by_text("No earlier run").wait_for()
    page.get_by_role("button", name="Set as baseline").click()
    page.locator(".list-item .baseline-mark").wait_for()
    page.get_by_role("button", name="Re-run").click()
    page.get_by_role("button", name="Open session").wait_for(timeout=60_000)
    page.get_by_role("button", name="Open session").click()
    page.get_by_role("button", name="Before/after").click()
    page.get_by_text("Against the baseline").wait_for()
    page.get_by_text("Kernel time per task").wait_for()
    assert page.locator(".session-group summary", has_text="Project · MatMul example").count() == 1
    project = api.list_projects()["projects"][0]
    assert "s0.t0" in project["known_tasks"]
    assert not page.errors, page.errors


def test_theme_switch(page):
    page.get_by_text(HOME).wait_for()
    bg = lambda: page.evaluate("getComputedStyle(document.body).backgroundColor")
    page.locator("#theme-switch button[data-theme='dark']").click()
    page.get_by_text(HOME).wait_for()
    assert page.evaluate("document.documentElement.dataset.theme") == "dark"
    assert bg() == "rgb(23, 21, 26)"  # TornadoVM Black
    page.screenshot(path=str(Path(os.environ.get("UI_SHOTS", "/tmp")) / "ui-start-dark.png"), full_page=True)
    page.locator("#theme-switch button[data-theme='light']").click()
    assert bg() == "rgb(244, 243, 245)"
    page.screenshot(path=str(Path(os.environ.get("UI_SHOTS", "/tmp")) / "ui-start-light.png"), full_page=True)
    page.reload()
    assert page.evaluate("document.documentElement.dataset.theme") == "light"  # remembered
    assert not page.errors, page.errors


def test_size_sweep_goal(page, api, tmp_path):
    to_system(page)
    new_profile(page, "Java code", "From which input size?")
    (tmp_path / "app-classes").mkdir()
    set_program(page, tmp_path / "app-classes")
    page.locator("label.field:has-text('Main class') input").fill("demo.Main")
    page.locator("label.field:has-text('Arguments') input").first.fill("--size {size}")
    page.locator("details.advanced > summary").click()
    page.locator("label.field:has-text('Plain Java extra arguments') input").fill("--sequential")
    for label in ("SPIRV 0:0", "OPENCL 1:0", "OPENCL 1:1", "OPENCL 1:2"):
        box = page.locator(f"label.check:has-text('{label}') input")
        if box.is_checked():
            box.uncheck()
    page.locator("label.check:has-text('PTX 2:0') input").check()
    page.locator("label.check:has-text('Plain Java') input").check()
    page.locator("label.field:has-text('Input sizes') input").fill("64, 1024")
    page.get_by_role("button", name="Start sweep").click()
    page.get_by_role("button", name="Open sweep").wait_for(timeout=90_000)
    page.get_by_role("button", name="Open sweep").click()
    page.get_by_text("faster than plain Java").first.wait_for()
    page.locator(".plot .main-svg").first.wait_for()
    page.screenshot(path=str(Path(os.environ.get("UI_SHOTS", "/tmp")) / "ui-sweep.png"), full_page=True)
    assert not page.errors, page.errors


def test_settings_gpu_servers_and_running_jvm(page, api):
    to_system(page)
    nav(page, "Settings")
    page.locator("label.field:has-text('SSH destinations') input").fill("me@gpu-a, me@gpu-b")
    page.get_by_role("button", name="Save and re-scan").click()
    page.get_by_text("Saved. System re-scanned.").wait_for()
    assert api.get_settings()["settings"]["remote_hosts"] == ["me@gpu-a", "me@gpu-b"]
    nav(page, "TornadoVM profiling")
    page.locator(".segmented button:text-is('Java code')").click()
    page.locator(".segmented button:text-is('GPU server · me@gpu-b')").click()
    page.locator(".segmented button.active:text-is('GPU server · me@gpu-b')").wait_for()
    page.get_by_role("button", name="Copy as command").click()
    assert page.locator("pre.command").inner_text().startswith("tornado-perf remote me@gpu-b run")
    nav(page, "Java profiling")
    page.locator(".segmented button:text-is('A running JVM')").click()
    page.get_by_role("button", name="Find running JVMs").wait_for()  # opened and searching right away
    page.locator("text=/No running JVMs found|PID|jcmd not found/").first.wait_for()
    nav(page, "Sessions")
    page.get_by_role("button", name="Fetch from server…").click()
    assert page.locator("input[list='remote-hosts']").input_value() == "me@gpu-a"
    assert not page.errors, page.errors


FAKE_APP = ROOT / "packages" / "tornado-perf-core" / "tests" / "data" / "fake_app.py"


def _fill_trace(page, command, goal="Quick check"):
    new_profile(page, "An application", goal)
    page.locator("label.field:has-text('Start command') textarea").fill(command)


@pytest.mark.skipif(sys.platform.startswith("win"), reason="shell quoting / SIGTERM")
def test_trace_program_and_server(page, api, tmp_path):
    to_system(page)
    _fill_trace(page, f"{shlex.quote(sys.executable)} {shlex.quote(str(FAKE_APP))} program 3", "Where does the time go?")
    page.get_by_role("button", name="Start", exact=True).click()
    page.get_by_role("button", name="Open session").wait_for(timeout=60_000)
    page.get_by_role("button", name="Open session").click()
    page.get_by_role("button", name="Findings").click()
    page.get_by_text("Data transfers dominate").first.wait_for()
    page.get_by_role("button", name="TornadoVM", exact=True).click()
    page.get_by_role("button", name="Open in TornadoViz").wait_for()
    # "Run next" opens New profile with the same application and the suggested goal
    page.get_by_role("button", name="Findings").click()
    page.get_by_role("button", name="Run next: See every transfer and allocation").first.click()
    page.locator(".goal.active", has_text="Where does the time go?").wait_for()
    assert "program 3" in page.locator("label.field:has-text('Start command') textarea").input_value()

    # a server, stopped by hand
    import socket
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    _fill_trace(page, f"{shlex.quote(sys.executable)} {shlex.quote(str(FAKE_APP))} server {port}")
    page.locator("label.field:has-text('Ready when') select").select_option("log")
    page.locator("label.field:has-text('Text or regex') input").fill("listening on")
    page.locator("label.field:has-text('Stop') select").select_option("manual")
    page.get_by_role("button", name="Start", exact=True).click()
    page.get_by_role("button", name="Stop & collect").wait_for(timeout=30_000)
    page.get_by_text("[trace] ready after").first.wait_for(timeout=30_000)
    import urllib.request
    urllib.request.urlopen(f"http://127.0.0.1:{port}/work").read()
    page.get_by_role("button", name="Stop & collect").click()
    page.get_by_role("button", name="Open session").wait_for(timeout=60_000)
    traces = [s for s in api.list_sessions()["sessions"] if s["kind"] == "trace"]
    assert len(traces) == 2 and all(s["status"] == "completed" for s in traces)
    page.screenshot(path=str(Path(os.environ.get("UI_SHOTS", "/tmp")) / "ui-trace.png"), full_page=True)
    assert "null" not in page.inner_text("main")
    assert not page.errors, page.errors


def test_trace_collect_variant(page, api):
    to_system(page)
    new_profile(page, "An application", "Quick check")
    page.get_by_text("Start it yourself").click()
    page.get_by_role("button", name="Prepare settings").click()
    page.get_by_text("IntelliJ / Eclipse: VM options").wait_for()
    options = page.locator("pre").first.inner_text()
    assert "-Dtornado.profiler=True" in options
    pending = [s for s in api.list_sessions()["sessions"] if s["kind"] == "trace"][0]
    # run the "application" the way a user would, with the shown VM options
    subprocess.run([sys.executable, str(FAKE_APP), "program", "2"], check=True, capture_output=True,
                   env={**os.environ, "JAVA_TOOL_OPTIONS": options})
    page.get_by_role("button", name="Collect", exact=True).click()
    page.get_by_text("Stored in").wait_for()
    assert api._store.get(pending["id"]).status == "completed"
    assert not page.errors, page.errors


@pytest.mark.skipif(shutil.which("javac") is None or shutil.which("jcmd") is None, reason="needs a JDK")
def test_trace_copy_command_from_running_app(page, api, tmp_path):
    classes = tmp_path / "classes"
    subprocess.run(["javac", "-d", str(classes), str(CORE_DATA / "Busy.java")], check=True)
    proc = subprocess.Popen(["java", "-cp", str(classes), "Busy", "60000", "--port", "8097"],
                            stdout=subprocess.PIPE, text=True)
    try:
        assert proc.stdout.readline().strip() == "busy started"
        to_system(page)
        new_profile(page, "An application", "Quick check")
        page.get_by_role("button", name="Copy from a running app…").click()
        row = page.locator("tr", has_text="Busy")
        row.get_by_role("button", name="Use this command").click()
        page.get_by_text("Command copied into the form.").wait_for()
        command = page.locator("label.field:has-text('Start command') textarea").input_value()
        assert "Busy 60000 --port 8097" in command and "-cp" in command
        assert page.locator("label.field:has-text('URL') input").input_value() == "http://127.0.0.1:8097/"
        assert not page.errors, page.errors
    finally:
        proc.kill()


@pytest.mark.skipif(sys.platform.startswith("win"), reason="POSIX launcher script")
def test_my_apps_jitllm_record_and_inside(page, api, tmp_path, monkeypatch):
    import stat
    home = tmp_path / "repositories" / "jitLLM"
    home.mkdir(parents=True)
    launcher = home / "jitllm"
    launcher.write_text(f"#!/bin/sh\nexec {sys.executable} {CORE_DATA / 'fake_jitllm.py'} \"$@\"\n")
    launcher.chmod(launcher.stat().st_mode | stat.S_IEXEC)
    (tmp_path / "models").mkdir()
    (tmp_path / "models" / "tiny.gguf").write_bytes(b"x")
    monkeypatch.setenv("HOME", str(tmp_path))
    page.reload()
    page.get_by_text(HOME).wait_for()
    nav(page, "TornadoVM profiling")
    page.locator(".app-card", has_text="jitLLM").click()
    page.get_by_role("button", name="Record").wait_for()
    assert "tiny.gguf" in page.locator("label.field:has-text('Model') select").input_value()
    page.locator("label.field:has-text('Tokens to generate') input").fill("4")
    page.locator(".goal", has_text="Overview").click()
    page.get_by_role("button", name="Record").click()
    page.get_by_role("button", name="Open session").wait_for(timeout=60_000)
    page.get_by_role("button", name="Open session").click()
    page.get_by_text("jitLLM's own numbers").wait_for()
    page.get_by_text("Phases (TornadoVM device time)").wait_for()
    assert page.locator("td", has_text="decode").count() >= 1
    page.locator(".plot .main-svg").first.wait_for()
    page.screenshot(path=str(Path(os.environ.get("UI_SHOTS", "/tmp")) / "ui-app-inside.png"), full_page=True)
    # Detailed: the bytecode log opens in TornadoViz
    page.evaluate("go('app', 'jitllm')")
    page.locator(".goal", has_text="Detailed").click()
    page.get_by_role("button", name="Record").click()
    page.get_by_role("button", name="Open session").wait_for(timeout=60_000)
    page.get_by_role("button", name="Open session").click()
    page.get_by_role("button", name="Open in TornadoViz").click()
    page.get_by_role("button", name="Memory timeline").wait_for()
    assert api.list_apps()["apps"][0]["values"]["max_new_tokens"] == "4"  # remembered
    assert not page.errors, page.errors


@pytest.mark.skipif(shutil.which("javac") is None or shutil.which("jfr") is None, reason="needs a JDK with jfr")
def test_java_profiling_finds_the_hot_method(page, api, tmp_path):
    """1 · Java profiling: a plain Java program (no TornadoVM), JFR, the hot method as a candidate."""
    classes = tmp_path / "classes"
    subprocess.run(["javac", "-d", str(classes), str(CORE_DATA / "Busy.java")], check=True)
    to_system(page)
    nav(page, "Java profiling")
    page.locator(".segmented button:text-is('Java code')").click()
    page.get_by_text("Runs on the JVM").wait_for()
    assert page.locator(".goal").count() == 0  # no goals here: JFR (+ async-profiler)
    set_program(page, classes)  # a folder of compiled classes: the toolkit asks for the main class
    page.locator("label.field:has-text('Main class') input").fill("Busy")
    page.locator("label.field:has-text('Arguments') input").first.fill("4000")
    page.get_by_role("button", name="Copy as command").click()
    assert "--launcher plain" in page.locator("pre.command").inner_text()
    page.get_by_role("button", name="Start", exact=True).click()
    page.get_by_role("button", name="Open session").wait_for(timeout=90_000)
    page.get_by_role("button", name="Open session").click()
    page.get_by_role("button", name="Hot spots").wait_for()
    assert page.locator(".tabs button").first.inner_text() == "Hot spots"
    page.get_by_role("button", name="Findings").click()
    page.get_by_text("Candidate for TornadoVM: Busy.main").wait_for(timeout=30_000)
    page.get_by_role("button", name="Run next: After porting: profile the TornadoVM version").click()
    page.locator("#nav button.active[data-view='tornado']").wait_for()
    assert not page.errors, page.errors


@pytest.mark.skipif(shutil.which("javac") is None or shutil.which("jfr") is None, reason="needs a JDK with jfr")
def test_java_profiling_of_a_single_java_file(page, api, tmp_path):
    """Pass one Java class: the .java file is compiled for you."""
    src = tmp_path / "My Code" / "Busy.java"
    src.parent.mkdir()
    shutil.copy(CORE_DATA / "Busy.java", src)
    api._next_path = str(src)
    to_system(page)
    nav(page, "Java profiling")
    page.locator(".segmented button:text-is('Java code')").click()
    page.get_by_role("button", name="File…").click()
    page.get_by_text("Java source: compiled for you").wait_for()
    assert page.locator("label.field:has-text('Program') input").first.input_value() == str(src)
    assert page.locator("label.field:has-text('Main class *')").count() == 0  # nothing else is required
    page.locator("label.field:has-text('Arguments') input").first.fill("3000")
    page.get_by_role("button", name="Copy as command").click()
    assert str(src) in page.locator("pre.command").inner_text()
    page.get_by_role("button", name="Start", exact=True).click()
    page.get_by_role("button", name="Open session").wait_for(timeout=90_000)
    page.get_by_role("button", name="Open session").click()
    page.get_by_role("button", name="Hot spots").wait_for()
    assert not page.errors, page.errors


def test_goals_not_available_here_are_hidden(page, api, monkeypatch):
    """A goal this machine cannot deliver (e.g. Energy on Apple Metal) is hidden, with one line why."""
    from tornado_perf_core import goals
    real = goals.availability
    monkeypatch.setattr(goals, "availability", lambda gid, env: {"available": False, "note": "Needs power readings."}
                        if gid == "energy" else real(gid, env))
    page.get_by_text(HOME).wait_for()
    nav(page, "TornadoVM profiling")
    page.locator(".goal.active").wait_for()
    assert page.locator(".goal", has_text="Energy").count() == 0
    assert "Not on this machine: Energy (Needs power readings)" in page.locator(".goal-hidden").inner_text()
    assert not page.errors, page.errors


def test_clean_up_sessions(page, api):
    from tornado_perf_core.sessions import COMPLETED, FAILED
    store = api._store
    keep = store.create("keep me", status=COMPLETED)
    bad1, bad2 = store.create("broken one", status=FAILED), store.create("broken two", status=FAILED)
    page.get_by_text(HOME).wait_for()
    page.evaluate("go('sessions')")
    page.locator(".list-item", has_text="keep me").wait_for()
    page.get_by_role("button", name="Clean up…").click()
    page.get_by_role("button", name="Failed and cancelled").click()
    page.get_by_text("2 selected").wait_for()
    assert page.locator(f".pick[data-id='{keep.id}']").is_checked() is False
    page.get_by_role("button", name="Delete selected").click()
    dialog = page.get_by_role("alertdialog")
    assert "Delete 2 sessions" in dialog.inner_text()
    dialog.get_by_role("button", name="Delete").click()
    page.get_by_text("Deleted 2 sessions").wait_for()
    assert [s.id for s in store.list()] == [keep.id]
    assert page.locator(".list-item", has_text="broken one").count() == 0
    assert not page.errors


def test_bin_next_to_each_session(page, api):
    from tornado_perf_core.sessions import COMPLETED
    store = api._store
    keep, drop = store.create("keep me", status=COMPLETED), store.create("drop me", status=COMPLETED)
    page.get_by_text(HOME).wait_for()
    page.evaluate("go('sessions')")
    page.locator(".list-item", has_text="drop me").wait_for()
    assert page.locator(".list-item .bin").count() == 2
    page.get_by_role("button", name="Delete session drop me").click()
    dialog = page.get_by_role("alertdialog")
    assert dialog.get_by_role("button", name="Cancel").evaluate("b => b === document.activeElement")
    page.keyboard.press("Escape")  # changed my mind: nothing happens
    assert dialog.count() == 0 and store.path(drop.id).exists()
    page.get_by_role("button", name="Delete session drop me").click()
    assert "Delete 1 session" in dialog.inner_text()
    dialog.get_by_role("button", name="Delete").click()
    page.get_by_text("Deleted 1 session").wait_for()
    assert [s.id for s in store.list()] == [keep.id]
    assert page.locator(".list-item", has_text="drop me").count() == 0
    assert not page.errors



def test_no_browser_dialogs():
    """confirm()/alert() are drawn by the OS with the icon of the program running the page
    (Python's when started from source): the UI uses its own dialog instead."""
    import re
    js = re.sub(r"//[^\n]*", "", (ROOT / "app/src/tornadovm_perf_toolkit/web/app.js").read_text())
    assert not re.search(r"(?<![\w.])(confirm|alert|prompt)\(", js)
