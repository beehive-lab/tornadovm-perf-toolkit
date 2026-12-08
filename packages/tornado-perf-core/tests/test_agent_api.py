# SPDX-License-Identifier: Apache-2.0
"""The agent API (docs/AGENT_API.md): tools, errors, policy, long runs, the MCP server, and one
end-to-end profiling loop against the stand-in TornadoVM."""
import importlib.util
import io
import json
import os
import shutil
import sys
import threading
import time
from pathlib import Path

import pytest

from tornado_perf_core.agent import AgentApi, AgentError, Policy, tool_definitions
from tornado_perf_core.agent.api import trim
from tornado_perf_core.agent.mcp import McpServer
from tornado_perf_core.cli import main
from tornado_perf_core.sessions import SessionStore
from tornado_perf_core.settings import Settings

DATA = Path(__file__).parent / "data"
ROOT = Path(__file__).resolve().parents[3]


@pytest.fixture
def sdk(tmp_path):
    root = tmp_path / "sdk"
    (root / "bin").mkdir(parents=True)
    for name in ("devices_mixed.txt", "bytecodes.txt"):
        shutil.copy(DATA / name, root / "bin" / name)
    shutil.copy(DATA / "fake_tornado.py", root / "bin" / "tornado.py")
    return root


@pytest.fixture
def app(tmp_path):
    folder = tmp_path / "work" / "app"
    folder.mkdir(parents=True)
    return folder


@pytest.fixture
def api(sdk, tmp_path, app):
    settings = Settings(tornado_sdk=str(sdk), sessions_dir=str(tmp_path / "sessions"))
    api = AgentApi(settings, Policy.load(allowed_roots=[str(app.parent)]))
    yield api
    api.shutdown()


def program(app, **extra):
    return {"app": {"classpath": str(app), "main_class": "demo.Main"}, "tasks": ["compute.mxm"], **extra}


def error_of(api, tool, args) -> dict:
    with pytest.raises(AgentError) as info:
        api.call(tool, args)
    return info.value.to_dict()


def test_tool_definitions_are_valid_and_match_the_handlers():
    tools = tool_definitions()
    names = [t["name"] for t in tools]
    assert len(names) == len(set(names))
    for t in tools:
        assert t["description"] and t["inputSchema"]["type"] == "object"
        assert hasattr(AgentApi, "t_" + t["name"]), t["name"]
    assert {"environment", "start_profile", "job_status", "findings", "rerun", "diff", "cancel"} <= set(names)


def test_environment_and_goals_are_compact(api):
    env = api.call("environment")
    assert env["agent_api"] == 1
    assert [t["key"] for t in env["targets"]][-1] == "java" and "ptx:2:0" in [t["key"] for t in env["targets"]]
    assert env["limits"]["adhoc_programs"] is True
    assert len(json.dumps(env)) < 4000  # `system --json` is ~40 KB
    goals = {g["id"]: g for g in api.call("goals")["goals"]}
    assert goals["devices"]["kind"] == "compare" and goals["size"]["kind"] == "sweep"


def test_errors_say_what_to_do(api, app):
    e = error_of(api, "start_profile", {**program(app), "targets": ["cuda:9:9"]})
    assert e["code"] == "unknown-target" and "ptx:2:0" in e["valid"]
    e = error_of(api, "start_profile", {**program(app), "targets": ["ptx:2:0"], "goal": "devices", "kind": "run"})
    assert e["code"] == "goal-needs-kind" and e["fix"]["arguments"]["kind"] == "compare"
    e = error_of(api, "start_profile", {**program(app), "targets": ["ptx:2:0"], "goal": "fast"})
    assert e["code"] == "unknown-goal" and "quick" in e["valid"]
    e = error_of(api, "start_profile", {**program(app), "targets": ["ptx:2:0"], "colour": "red"})
    assert e["code"] == "invalid-argument" and "goal" in e["valid"]
    e = error_of(api, "start_profile", {"targets": ["ptx:2:0"]})
    assert e["code"] == "app-missing"
    e = error_of(api, "start_profile", {**program(app), "targets": ["ptx:2:0"], "kind": "sweep",
                                        "sweep": {"values": "64,128"}})
    assert e["code"] == "invalid-argument" and "{size}" in e["message"]
    e = error_of(api, "job_status", {"session": "../../etc"})
    assert e["code"] == "unknown-session"
    e = error_of(api, "findings", {"session": "nope"})
    assert e["code"] == "unknown-session"
    e = error_of(api, "frobnicate", {})
    assert e["code"] == "unknown-tool" and "start_profile" in e["valid"]
    e = error_of(api, "job_status", {"session": 3})
    assert e["code"] == "invalid-argument"


def test_policy_limits_what_runs(api, app, tmp_path, sdk):
    e = error_of(api, "start_profile", {"app": {"classpath": str(tmp_path / "elsewhere"), "main_class": "M"},
                                        "targets": ["ptx:2:0"]})
    assert e["code"] == "policy-denied" and e["valid"] == [str(app.parent.resolve())]
    e = error_of(api, "start_profile", {"app": {"classpath": f"{app}{os.pathsep}/usr/lib", "main_class": "M"},
                                        "targets": ["ptx:2:0"]})
    assert e["code"] == "policy-denied"
    e = error_of(api, "start_profile", {**program(app), "targets": ["ptx:2:0"],
                                        "jvm_options": ["-javaagent:/tmp/evil.jar"]})
    assert e["code"] == "policy-denied"
    e = error_of(api, "start_profile", {**program(app), "targets": ["ptx:2:0"], "repeat": 61})
    assert e["code"] == "limit-exceeded"
    # without --allow-root: only projects and recorded sessions
    closed = AgentApi(api.settings, Policy())
    e = error_of(closed, "start_profile", {**program(app), "targets": ["ptx:2:0"]})
    assert e["code"] == "policy-denied" and "project create" in e["hint"]
    # a session recorded elsewhere (imported zip) is never re-run through the agent API
    done = api.call("start_profile", {**program(app), "targets": ["ptx:2:0"], "wait_s": 30})
    zipped = tmp_path / "s.zip"
    api.sessions.export_zip(done["session"], zipped)
    other = SessionStore(tmp_path / "other")
    foreign = other.import_zip(zipped)
    api.sessions = other
    e = error_of(api, "rerun", {"session": foreign.id})
    assert e["code"] == "untrusted-session"
    e = error_of(api, "start_profile", {"from_session": foreign.id})
    assert e["code"] == "untrusted-session"


def test_dry_run_shows_the_command_and_runs_nothing(api, app):
    plan = api.call("start_profile", {**program(app, repeat=2, warmup=1), "targets": ["ptx:2:0", "java"],
                                      "goal": "devices", "dry_run": True})
    assert plan["dry_run"] and plan["kind"] == "compare" and plan["launches"] == 6
    assert plan["equivalent_command"].startswith("tornado-perf compare --target ptx:2:0 --target java --goal devices")
    assert plan["program"]["main_class"] == "demo.Main"
    assert api.call("sessions")["sessions"] == []


def test_long_run_status_progress_and_cancel(api, app):
    slow = program(app, args=["--size", "300000"], repeat=3)  # ~3 s per launch on the stand-in GPU
    started = api.call("start_profile", {**slow, "targets": ["ptx:2:0"], "wait_s": 0})
    sid = started["session"]
    assert started["status"] == "running" and started["progress"]["total"] == 3
    assert {a["tool"] for a in started["next_actions"]} == {"job_status", "cancel"}
    e = error_of(api, "start_profile", {**slow, "targets": ["ptx:2:0"], "wait_s": 0})
    assert e["code"] == "busy" and e["retryable"] and e["fix"]["arguments"]["session"] == sid
    e = error_of(api, "findings", {"session": sid})
    assert e["code"] == "not-finished"
    seen = []
    stop = threading.Event()
    threading.Timer(0.5, stop.set).start()
    status = api.call("job_status", {"session": sid, "wait_s": 10}, progress=lambda *p: seen.append(p),
                      cancelled=stop)  # the client stops waiting: the call returns, the run goes on
    assert status["status"] == "running" and seen and seen[0][1] == 3
    t0 = time.time()
    assert api.call("cancel", {"session": sid})["status"] == "cancelled"
    assert time.time() - t0 < 10
    final = api.call("job_status", {"session": sid})
    assert final["status"] == "cancelled" and "partial" in final["note"]


def _running_elsewhere(api, owner_pid=None):
    """A session on disk that another process (desktop app, CLI, other agent server) is running."""
    session = api.sessions.create("other · PTX", kind="run", status="running", tools=["tornado-profiler"],
                                  target={"key": "ptx:2:0"}, config={"timeout_s": 60, "repetitions": 1})
    if owner_pid is not None:
        (api.sessions.path(session.id) / "agent-owner.json").write_text(
            json.dumps({"pid": owner_pid, "host": __import__("socket").gethostname()}), encoding="utf-8")
    return session


def _hold_lock(root, session_id):
    """Another process measuring: it holds the measurement lock of the session folder."""
    import subprocess
    code = ("import sys, time; from pathlib import Path; from tornado_perf_core.measure_lock import MeasureLock; "
            "lock = MeasureLock(Path(sys.argv[1])); lock.acquire(sys.argv[2]); print('locked', flush=True); time.sleep(60)")
    env = {**os.environ, "PYTHONPATH": str(ROOT / "packages" / "tornado-perf-core" / "src")}
    proc = subprocess.Popen([sys.executable, "-c", code, str(root), session_id], stdout=subprocess.PIPE, text=True,
                            env=env)
    assert proc.stdout.readline().strip() == "locked"
    return proc


@pytest.mark.skipif(sys.platform.startswith("win"), reason="process ids")
def test_runs_of_other_processes(api, app):
    live = _running_elsewhere(api)
    other = _hold_lock(api.sessions.root, live.id)
    (api.sessions.path(live.id) / "agent-owner.json").write_text(
        json.dumps({"pid": other.pid, "host": __import__("socket").gethostname()}), encoding="utf-8")
    try:
        status = api.call("job_status", {"session": live.id, "wait_s": 0})
        assert status["status"] == "running" and status["elsewhere"] and str(other.pid) in status["note"]
        e = error_of(api, "start_profile", {**program(app), "targets": ["java"], "wait_s": 0})
        assert e["code"] == "busy" and e["valid"] == [live.id]  # one measurement at a time, across processes
        assert error_of(api, "cancel", {"session": live.id})["code"] == "not-finished"
        assert error_of(api, "findings", {"session": live.id})["code"] == "not-finished"
    finally:
        other.kill()
        other.wait()
    assert api.call("job_status", {"session": live.id, "wait_s": 0})["status"] == "interrupted"  # its owner died
    assert api.call("start_profile", {**program(app), "targets": ["java"], "wait_s": 30})["status"] == "completed"


@pytest.mark.skipif(sys.platform.startswith("win"), reason="process ids")
def test_a_run_waits_for_the_measurement_lock(api, app):
    from tornado_perf_core.runner import Runner
    from tornado_perf_core.sessions import RunConfig
    other = _hold_lock(api.sessions.root, "someone-else")
    try:
        session = Runner(api.sessions).start(api.env, RunConfig(classpath=str(app), main_class="demo.Main"),
                                             api.env.target("java"), ["jfr"])
        time.sleep(1.0)
        waiting = api.sessions.get(session.id)
        assert waiting.status == "pending" and "someone-else" in waiting.message
    finally:
        other.kill()
        other.wait()
    deadline = time.time() + 30
    while api.sessions.get(session.id).status in ("pending", "running") and time.time() < deadline:
        time.sleep(0.2)
    done = api.sessions.get(session.id)
    assert done.status == "completed" and not done.message and done.environment.get("load")


def test_runs_of_the_desktop_app_or_cli_are_judged_by_their_time_limit(api):
    recent = _running_elsewhere(api)  # no owner file: started by the desktop app or the CLI
    assert api.call("job_status", {"session": recent.id, "wait_s": 0})["status"] == "running"
    old = time.time() - 3600  # longer ago than the launches' time limits allow
    for root, dirs, files in os.walk(api.sessions.path(recent.id)):
        for name in [*files, "."]:
            os.utime(os.path.join(root, name), (old, old))
    assert api.call("job_status", {"session": recent.id, "wait_s": 0})["status"] == "interrupted"


def test_failed_run_shows_the_output(api, app):
    failed = api.call("start_profile", {**program(app), "args": ["--fail"], "targets": ["ptx:2:0"], "wait_s": 30})
    assert failed["status"] == "failed" and "code 3" in failed["message"]
    assert any("simulated failure" in x for x in failed["output_tail"])
    assert failed["next_actions"][0]["tool"] == "read_output"
    lines = api.call("read_output", {"session": failed["session"], "grep": "simulated"})["lines"]
    assert lines == ["simulated failure"]


def test_findings_next_actions_rerun_and_diff(api, app):
    first = api.call("start_profile", {**program(app, args=["--heavy-transfers"], repeat=3), "targets": ["ptx:2:0"],
                                       "goal": "quick", "wait_s": 30})
    assert first["status"] == "completed" and first["findings"][0]["id"] == "transfers-dominate"
    assert first["breakdown"]["share"]["copy_in"] > first["breakdown"]["share"]["kernel"]
    tools = [(a["tool"], a["arguments"].get("goal")) for a in first["next_actions"]]
    assert ("start_profile", "breakdown") in tools and ("rerun", None) in tools
    full = api.call("findings", {"session": first["session"], "finding": "transfers-dominate"})["finding"]
    assert "demo.MatMul.matrixMultiplication" in full["prompt_context"] and full["snippet"]
    assert error_of(api, "findings", {"session": first["session"], "finding": "x"})["code"] == "unknown-finding"
    after = api.call("rerun", {"session": first["session"], "changes": {"args": []}, "wait_s": 30})
    d = after["diff"]
    assert d["against"] == "rerun_of" and d["before"] == first["session"]
    copy_in = next(m for m in d["metrics"] if m["metric"].startswith("Copy-in"))
    assert copy_in["change"] < -0.5 and copy_in["verdict"] == "better"
    assert "transfers-dominate" not in {f["id"] for f in after["findings"]}
    assert api.call("diff", {"after": after["session"]})["diff"]["before"] == first["session"]  # previous run
    assert api.call("baseline", {"session": first["session"], "action": "set"})["baseline"] == first["session"]
    assert api.call("diff", {"after": after["session"]})["diff"]["against"] == "baseline"
    listed = api.call("sessions")["sessions"]
    assert [s["session"] for s in listed][:2] == [after["session"], first["session"]]


FAKE_MVNW = """#!/bin/sh
# Stand-in for a Maven wrapper: "compiles" src/demo.flags into target/classes, or fails on a syntax error.
if grep -q SYNTAX src/demo.flags; then
  echo "[ERROR] /p/src/main/java/demo/MatMul.java:[12,5] ';' expected"
  echo "[ERROR] BUILD FAILURE"
  exit 1
fi
mkdir -p target/classes && cp src/demo.flags target/classes/demo.flags
"""


@pytest.mark.skipif(sys.platform.startswith("win"), reason="POSIX shell wrapper")
def test_build_before_rerun(api, tmp_path):
    from tornado_perf_core.projects import detect
    folder = tmp_path / "work" / "matmul"
    (folder / "src").mkdir(parents=True)
    (folder / "pom.xml").write_text("<project/>", encoding="utf-8")
    (folder / "mvnw").write_text(FAKE_MVNW, encoding="utf-8")
    (folder / "mvnw").chmod(0o755)
    (folder / "src" / "demo.flags").write_text("--heavy-transfers --extra-ms 250\n", encoding="utf-8")
    project = detect(folder, run_build_tool=False)
    project.config["main_class"], project.config["device_tasks"] = "demo.Main", ["compute.mxm"]
    project = api.projects.save(project)
    first = api.call("start_profile", {"project": project.id, "targets": ["ptx:2:0"], "build": True, "repeat": 3,
                                       "wait_s": 30})
    assert first["status"] == "completed" and first["build"]["command"].endswith("-DskipTests compile")
    assert first["findings"][0]["id"] == "transfers-dominate"
    assert {"tool": "rerun", "arguments": {"session": first["session"], "build": True}} in [
        {k: a[k] for k in ("tool", "arguments")} for a in first["next_actions"]]
    (folder / "src" / "demo.flags").write_text("SYNTAX\n", encoding="utf-8")  # a change that does not compile
    e = error_of(api, "rerun", {"session": first["session"], "build": True})
    assert e["code"] == "build-failed" and "';' expected" in e["details"]["problems"][0]
    (folder / "src" / "demo.flags").write_text("\n", encoding="utf-8")  # the fix
    after = api.call("rerun", {"session": first["session"], "build": True, "wait_s": 30})
    assert after["diff"]["wall_change"] < -0.3 and "transfers-dominate" not in {f["id"] for f in after["findings"]}
    e = error_of(api, "start_profile", {**program(tmp_path / "work" / "app"), "targets": ["java"], "build": True})
    assert e["code"] == "invalid-argument" and "project" in e["message"]


@pytest.mark.skipif(sys.platform.startswith("win"), reason="POSIX launcher script")
def test_record_app_recipe(api, tmp_path, monkeypatch):
    import stat
    monkeypatch.setenv("HOME", str(tmp_path))
    home = tmp_path / "repositories" / "jitLLM"
    home.mkdir(parents=True)
    launcher = home / "jitllm"
    launcher.write_text(f"#!/bin/sh\nexec {sys.executable} {DATA / 'fake_jitllm.py'} \"$@\"\n")
    launcher.chmod(launcher.stat().st_mode | stat.S_IEXEC)
    (tmp_path / "models").mkdir()
    (tmp_path / "models" / "small.gguf").write_bytes(b"x" * 10)
    listed = {x["id"]: x for x in api.call("apps")["apps"]}
    assert listed["jitllm"]["problems"] == [] and "overview" in [d["id"] for d in listed["jitllm"]["depths"]]
    # the folder holds the launcher that runs: only the one found, or one in an allowed folder
    elsewhere = tmp_path / "elsewhere"
    elsewhere.mkdir()
    e = error_of(api, "record_app", {"app": "jitllm", "settings": {"home": str(elsewhere)}})
    assert e["code"] == "policy-denied"
    assert error_of(api, "record_app", {"app": "nope"})["valid"] == ["jitllm"]
    assert error_of(api, "record_app", {"app": "jitllm", "settings": {"colour": "x"}})["code"] == "invalid-argument"
    plan = api.call("record_app", {"app": "jitllm", "settings": {"max_new_tokens": 5}, "dry_run": True})
    assert plan["argv"][0] == str(launcher) and plan["settings"]["max_new_tokens"] == "5"
    first = api.call("record_app", {"app": "jitllm", "settings": {"max_new_tokens": 5, "prompt": "one two"},
                                    "wait_s": 30})
    assert first["kind"] == "trace" and first["status"] == "completed", first
    phases = {p["phase"]: p for p in first["app"]["phases"]}
    assert phases["decode"]["steps"] == 5 and first["app"]["metrics"]
    assert any(a["tool"] == "rerun" for a in first["next_actions"])
    again = api.call("rerun", {"session": first["session"], "wait_s": 30})
    assert again["status"] == "completed" and again["diff"]["before"] == first["session"]


@pytest.mark.skipif(sys.platform.startswith("win"), reason="fake ssh uses bash")
def test_remote_host(api, sdk, tmp_path, monkeypatch):
    import shlex
    from tornado_perf_core import remote
    monkeypatch.setattr(remote, "SSH", str(DATA / "fake_ssh.py"))
    server = tmp_path / "server.json"
    server.write_text(json.dumps({"sessions_dir": str(tmp_path / "server-sessions")}), encoding="utf-8")
    api.settings.remote_command = " ".join(shlex.quote(p) for p in [
        sys.executable, "-m", "tornado_perf_core.cli", "--settings", str(server), "--tornado-sdk", str(sdk)])
    e = error_of(api, "environment", {"host": "me@gpu"})
    assert e["code"] == "policy-denied"
    api.policy.remote_hosts = ["me@gpu"]
    machine = api.call("environment", {"host": "me@gpu"})
    assert "ptx:2:0" in [t["key"] for t in machine["targets"]]
    e = error_of(api, "start_profile", {"host": "me@gpu", "app": {"classpath": "/x", "main_class": "M"},
                                        "targets": ["ptx:2:0"]})
    assert e["code"] == "policy-denied"
    from tornado_perf_core.projects import Project, ProjectStore
    ProjectStore(tmp_path / "projects").save(Project(id="mm", name="mm", source="manual", config={
        "main_class": "demo.Main", "classpath": "a", "device_tasks": ["compute.mxm"],
        "app_args": ["--heavy-transfers"]}))
    assert [p["id"] for p in api.call("projects", {"host": "me@gpu"})["projects"]] == ["mm"]
    started = api.call("start_profile", {"host": "me@gpu", "project": "mm", "targets": ["ptx:2:0"], "wait_s": 0})
    assert started["status"] == "running" and started["session"].startswith("remote-")
    done = api.call("job_status", {"session": started["session"], "wait_s": 60})
    assert done["status"] == "completed" and done["remote"]["host"] == "me@gpu" and done["repetitions"] == 3
    assert done["findings"][0]["id"] == "transfers-dominate"
    action = next(a for a in done["next_actions"] if a["tool"] == "start_profile")
    assert action["arguments"]["host"] == "me@gpu"  # next steps run where the data came from
    again = api.call("rerun", {"session": done["session"], "wait_s": 60})
    assert again["status"] == "completed" and again["remote"]["host"] == "me@gpu"
    e = error_of(api, "start_profile", {"host": "me@gpu", "project": "nope", "targets": ["ptx:2:0"], "wait_s": 60})
    assert e["code"] == "cannot-run" and e["details"]["remote_error_code"] == "unknown-project"


def test_compare_and_sweep_results(api, app):
    comp = api.call("start_profile", {**program(app), "targets": ["ptx:2:0", "opencl:1:1", "java"],
                                      "goal": "devices", "wait_s": 60})
    rows = {r["target"]: r for r in comp["comparison"]["rows"]}
    assert rows["ptx:2:0"]["speedup"] and rows["java"]["speedup"] == 1.0
    sweep = api.call("start_profile", {"from_session": comp["session"], "kind": "sweep", "goal": "size",
                                       "targets": ["java", "ptx:2:0"], "args": ["--size", "{size}"],
                                       "baseline_args": ["--sequential"], "sweep": {"values": ["64", "1024"]},
                                       "wait_s": 60})
    s = sweep["sweep"]
    assert s["crossover"]["accelerator_beats_java"]["value"] == "1024"
    assert [r["fastest"] for r in s["rows"]] == ["java", "ptx:2:0"]


def test_trim_keeps_results_under_the_limit():
    big = {"session": "x", "rows": [{"value": i, "text": "y" * 50} for i in range(500)], "lines": ["z" * 80] * 300}
    small = trim(big, 4000)
    assert len(json.dumps(small)) <= 4000 and small["session"] == "x"
    assert set(small["truncated"]) == {"rows", "lines"}
    assert trim({"a": 1}, 100) == {"a": 1}


def test_policy_file(tmp_path):
    f = tmp_path / "agent.toml"
    f.write_text('[agent]\nmax_launches = 20\nallowed_roots = ["."]\n', encoding="utf-8")
    p = Policy.load(f, max_run_seconds=30)
    assert p.max_launches == 20 and p.max_run_seconds == 30 and Path(p.allowed_roots[0]).is_absolute()
    assert Policy.load(default_root=str(tmp_path)).allowed_roots == [str(tmp_path.resolve())]  # the working folder
    assert Policy.load(default_root=str(tmp_path), allowed_roots=["/opt"]).allowed_roots == ["/opt"]
    assert Policy.load(default_root=str(tmp_path), projects_only=True).allowed_roots == []
    unknown = tmp_path / "agent.json"
    unknown.write_text('{"run_anything": true}', encoding="utf-8")
    with pytest.raises(ValueError):
        Policy.load(unknown)


# --- the command line ---------------------------------------------------------------------------


def test_cli_agent_call(sdk, app, tmp_path, capsys):
    settings = tmp_path / "s.json"
    settings.write_text(json.dumps({"sessions_dir": str(tmp_path / "sessions")}), encoding="utf-8")
    base = ["--settings", str(settings), "--tornado-sdk", str(sdk), "--json"]
    assert main([*base, "agent", "tools"]) == 0
    assert len(json.loads(capsys.readouterr().out)["tools"]) == len(tool_definitions())
    args = json.dumps({**program(app), "targets": ["ptx:2:0"], "wait_s": 0})
    assert main([*base, "agent", "call", "start_profile", args]) == 1  # outside the working folder: denied
    out = json.loads(capsys.readouterr().out)
    assert out["contract"] == 1 and out["error"] and out["error_detail"]["code"] == "policy-denied"
    assert out["error_code"] == "policy-denied"
    # one-shot: waits for the run to finish although wait_s is 0 (the process ends with the call)
    assert main([*base, "agent", "call", "start_profile", args, "--allow-root", str(app.parent)]) == 0
    out = json.loads(capsys.readouterr().out)
    assert out["contract"] == 1 and out["agent_api"] == 1 and out["status"] == "completed"


# --- the MCP server -----------------------------------------------------------------------------


class Pipe:
    """Feed lines to the server and collect what it writes."""

    def __init__(self, api):
        self.out = io.StringIO()
        self.server = McpServer(api, stdin=iter(()), stdout=self.out)

    def messages(self):
        return [json.loads(x) for x in self.out.getvalue().splitlines()]

    def request(self, mid, method, params=None, wait=True):
        self.server.dispatch({"jsonrpc": "2.0", "id": mid, "method": method, "params": params or {}})
        deadline = time.time() + 60
        while wait and time.time() < deadline:
            found = [m for m in self.messages() if m.get("id") == mid]
            if found:
                return found[0]
            time.sleep(0.05)
        return None


def test_mcp_protocol(api, app):
    pipe = Pipe(api)
    init = pipe.request(1, "initialize", {"protocolVersion": "2025-06-18", "capabilities": {}})["result"]
    assert init["protocolVersion"] == "2025-06-18" and "tools" in init["capabilities"] and init["instructions"]
    assert pipe.request(2, "initialize", {"protocolVersion": "1999-01-01"})["result"]["protocolVersion"] == "2025-11-25"
    assert pipe.request(3, "ping")["result"] == {}
    assert len(pipe.request(4, "tools/list")["result"]["tools"]) == len(tool_definitions())
    assert pipe.request(5, "nope/nope")["error"]["code"] == -32601
    assert pipe.request(6, "tools/call", {"name": "nope"})["error"]["code"] == -32602
    bad = pipe.request(7, "tools/call", {"name": "start_profile", "arguments": {"targets": ["x"]}})["result"]
    assert bad["isError"] and bad["structuredContent"]["error"]["code"] == "app-missing"
    assert json.loads(bad["content"][0]["text"]) == bad["structuredContent"]
    ok = pipe.request(8, "tools/call", {"name": "start_profile", "_meta": {"progressToken": "t"},
                                        "arguments": {**program(app, repeat=2), "targets": ["ptx:2:0"]}})["result"]
    assert not ok["isError"] and ok["structuredContent"]["status"] == "completed"
    progress = [m["params"] for m in pipe.messages() if m.get("method") == "notifications/progress"]
    assert progress and progress[0]["progressToken"] == "t" and progress[0]["total"] == 2
    sid = ok["structuredContent"]["session"]
    uris = [r["uri"] for r in pipe.request(9, "resources/list")["result"]["resources"]]
    assert f"tornado-perf://session/{sid}" in uris
    advice = pipe.request(10, "resources/read", {"uri": f"tornado-perf://session/{sid}/advice"})["result"]
    assert json.loads(advice["contents"][0]["text"])["session"] == sid
    assert pipe.request(11, "resources/read", {"uri": "tornado-perf://session/nope"})["error"]["code"] == -32602


def test_mcp_cancelled_request_gets_no_answer_and_the_run_goes_on(api, app):
    pipe = Pipe(api)
    pipe.request(1, "tools/call", {"name": "start_profile", "arguments": {
        **program(app, args=["--size", "200000"]), "targets": ["ptx:2:0"], "wait_s": 30}}, wait=False)
    time.sleep(0.5)
    pipe.server.dispatch({"jsonrpc": "2.0", "method": "notifications/cancelled", "params": {"requestId": 1}})
    time.sleep(0.6)
    assert not [m for m in pipe.messages() if m.get("id") == 1]
    running = list(api.runner.handles)
    assert len(running) == 1
    assert pipe.request(2, "tools/call", {"name": "cancel", "arguments": {"session": running[0]}})["result"][
        "structuredContent"]["status"] == "cancelled"


def test_mcp_server_stops_runs_when_the_client_goes_away(api, app):
    request = {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": "start_profile", "arguments": {
        **program(app, args=["--size", "300000"]), "targets": ["ptx:2:0"], "wait_s": 0}}}
    out = io.StringIO()
    t0 = time.time()
    McpServer(api, stdin=io.StringIO(json.dumps(request) + "\n"), stdout=out).serve()  # EOF after one request
    assert time.time() - t0 < 15
    answer = json.loads(out.getvalue().splitlines()[0])  # calls in flight still answer (a pipe may read on)
    assert answer["id"] == 1 and answer["result"]["structuredContent"]["status"] == "running"
    sessions = api.sessions.list()
    assert len(sessions) == 1 and sessions[0].status == "cancelled" and not api.runner.handles


@pytest.mark.skipif(sys.platform.startswith("win"), reason="POSIX signals")
def test_terminated_server_leaves_no_program_running(sdk, app, tmp_path):
    import signal
    import subprocess
    settings = tmp_path / "s.json"
    settings.write_text(json.dumps({"sessions_dir": str(tmp_path / "sessions")}), encoding="utf-8")
    env = {k: v for k, v in os.environ.items() if k not in ("TORNADO_SDK", "TORNADOVM_HOME")}
    env["PYTHONPATH"] = str(ROOT / "packages" / "tornado-perf-core" / "src")
    proc = subprocess.Popen([sys.executable, "-m", "tornado_perf_core.cli", "--settings", str(settings),
                             "--tornado-sdk", str(sdk), "mcp", "--allow-root", str(app.parent)],
                            stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, env=env)
    request = {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": "start_profile", "arguments": {
        **program(app, args=["--size", "600000"]), "targets": ["ptx:2:0"], "wait_s": 0}}}
    proc.stdin.write(json.dumps(request) + "\n")
    proc.stdin.flush()
    sid = json.loads(proc.stdout.readline())["result"]["structuredContent"]["session"]
    time.sleep(0.5)
    proc.send_signal(signal.SIGTERM)
    assert proc.wait(20) == 0
    store = SessionStore(tmp_path / "sessions")
    assert store.get(sid).status == "cancelled"  # cancelled = the program's process tree was stopped


JAVA_JAR = ROOT / "java" / "app" / "target" / "tornado-perf-app-0.1.0.jar"


@pytest.mark.parametrize("edition", ["python", "java"])
def test_end_to_end_loop_over_stdio(tmp_path, edition):
    """examples/agent/mcp_loop.py: a quick profile, the suggested next goal, the finding in full, a code
    change verified by a re-run (before/after), a baseline, and an input-size sweep. The same loop drives
    the Java edition's server when it has been built (java/: mvn package)."""
    server = None
    if edition == "java":
        if sys.platform.startswith("win") or not JAVA_JAR.is_file() or not shutil.which("java"):
            pytest.skip("the Java edition is not built here (cd java && mvn package)")
        server = [str(ROOT / "java" / "tornado-perf")]
    spec = importlib.util.spec_from_file_location("mcp_loop", ROOT / "examples" / "agent" / "mcp_loop.py")
    loop = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(loop)
    out = loop.run_loop(tmp_path, log=lambda *_: None, server=server)
    assert out["exit_code"] == 0
    assert out["first"]["findings"][0]["id"] == "transfers-dominate" and out["progress"]
    assert out["follow"]["status"] == "completed"
    assert "DataTransferMode.FIRST_EXECUTION" in out["detail"]["finding"]["prompt_context"]
    diff = out["after"]["diff"]
    assert diff["significant"] and diff["wall_change"] < -0.3
    assert "transfers-dominate" not in {f["id"] for f in out["after"]["findings"]}
    assert out["baseline"]["baseline"] == out["after"]["session"]
    assert out["sweep"]["sweep"]["crossover"]["accelerator_beats_java"]["value"] == "1024"


def test_interoperates_with_the_mcp_python_sdk(sdk, app, tmp_path):
    """The reference MCP client (optional; skipped when the `mcp` package is not installed)."""
    pytest.importorskip("mcp")
    anyio = pytest.importorskip("anyio")
    from mcp import ClientSession, StdioServerParameters
    from mcp.client.stdio import stdio_client

    settings = tmp_path / "s.json"
    settings.write_text(json.dumps({"sessions_dir": str(tmp_path / "sessions")}), encoding="utf-8")
    env = {k: v for k, v in os.environ.items() if k not in ("TORNADO_SDK", "TORNADOVM_HOME")}
    env["PYTHONPATH"] = str(ROOT / "packages" / "tornado-perf-core" / "src")
    params = StdioServerParameters(command=sys.executable, env=env, args=[
        "-m", "tornado_perf_core.cli", "--settings", str(settings), "--tornado-sdk", str(sdk), "mcp",
        "--allow-root", str(app.parent)])

    async def session():
        async with stdio_client(params) as (read, write):
            async with ClientSession(read, write) as s:
                await s.initialize()
                names = {t.name for t in (await s.list_tools()).tools}
                result = await s.call_tool("start_profile", {**program(app), "targets": ["ptx:2:0"], "wait_s": 30})
                return names, result

    names, result = anyio.run(session)
    assert "start_profile" in names
    is_error = getattr(result, "is_error", getattr(result, "isError", None))  # SDK 2.x / 1.x names
    structured = getattr(result, "structured_content", getattr(result, "structuredContent", None))
    assert is_error is False and structured["status"] == "completed"


def test_statistics():
    import math
    from tornado_perf_core.agent.stats import compare_times, t_cdf, welch
    assert abs(t_cdf(1.0, 1) - 0.75) < 1e-9  # Cauchy
    assert abs(t_cdf(1.5, 2) - (0.5 + 1.5 / (2 * math.sqrt(2 + 1.5 ** 2)))) < 1e-9
    assert abs(t_cdf(-2.0, 7) + t_cdf(2.0, 7) - 1) < 1e-12
    w = welch([1, 2, 3], [4, 5, 6])  # t = 3.674, df = 4: p = 0.0213
    assert abs(w["t"] - 3.6742) < 1e-3 and abs(w["df"] - 4) < 1e-9 and abs(w["p_value"] - 0.0213) < 5e-4
    clear = compare_times([1.00, 1.02, 0.98], [0.50, 0.51, 0.49])
    assert clear["significant"] and clear["p_value"] < 0.001 and clear["ci95"][0] < 0.5 < clear["ci95"][1]
    noisy = compare_times([1.0, 1.3, 0.8], [0.95, 1.25, 0.85])
    assert noisy["significant"] is False and noisy["p_value"] > 0.5
    tiny = compare_times([1.000, 1.001, 0.999], [0.990, 0.991, 0.989])  # real but under 3%
    assert tiny["p_value"] < 0.01 and tiny["significant"] is False
    assert compare_times([1.0], [0.5])["significant"] is None


MATMUL = """package demo;

public class MatMul {
    public static void matrixMultiplication(DoubleArray a, DoubleArray b, DoubleArray c, int n) {
        for (@Parallel int i = 0; i < n; i++) {
            double sum = 0;
            c.set(i, sum);
        }
    }

    public static void main(String[] args) {
        for (int it = 0; it < 10; it++) {
            TaskGraph tg = new TaskGraph("compute")
                .transferToDevice(DataTransferMode.EVERY_EXECUTION, a, b)
                .task("mxm", MatMul::matrixMultiplication, a, b, c, n)
                .transferToHost(DataTransferMode.EVERY_EXECUTION, c);
            TornadoExecutionPlan plan = new TornadoExecutionPlan(tg.snapshot());
            plan.execute();
        }
    }
}
"""


def test_code_hints_point_at_the_lines(api, app):
    src = app.parent / "src" / "main" / "java" / "demo"
    src.mkdir(parents=True)
    (src / "MatMul.java").write_text(MATMUL, encoding="utf-8")
    first = api.call("start_profile", {**program(app, args=["--heavy-transfers"]), "targets": ["ptx:2:0"],
                                       "wait_s": 30})
    detail = api.call("findings", {"session": first["session"], "finding": "transfers-dominate",
                                   "sources": str(app.parent)})
    edits = detail["code"]["edits"]
    assert [(e["file"], e["line"]) for e in edits] == [("src/main/java/demo/MatMul.java", 14),
                                                       ("src/main/java/demo/MatMul.java", 16)]
    assert "FIRST_EXECUTION, a, b)" in edits[0]["suggested"] and "UNDER_DEMAND" in edits[1]["suggested"]
    assert detail["code"]["kernels"][0]["line"] == 4
    from tornado_perf_core.agent.hints import code_hints
    f = {"id": "fp64-on-gpu", "tasks": [{"method": "demo.MatMul.matrixMultiplication"}]}
    fp = code_hints(f, [app.parent])["edits"]
    assert [e["line"] for e in fp] == [4, 6] and "FloatArray a" in fp[0]["suggested"]
    rebuilt = code_hints({"id": "plan-rebuilt"}, [app.parent])["edits"]
    assert [(e["line"], e["when"]) for e in rebuilt] == [(13, "inside a loop"), (17, "inside a loop")]
    assert error_of(api, "findings", {"session": first["session"], "finding": "transfers-dominate",
                                      "sources": "/etc"})["code"] == "policy-denied"


def test_inconclusive_before_after_suggests_more_launches(api, app):
    first = api.call("start_profile", {**program(app, repeat=1), "targets": ["ptx:2:0"], "wait_s": 30})
    after = api.call("rerun", {"session": first["session"], "wait_s": 30})
    assert after["diff"]["test"]["method"].startswith("threshold")  # single launches: no test
    more = after["next_actions"][0]
    assert more["tool"] == "rerun" and more["arguments"] == {
        "session": after["session"], "changes": {"repeat": 3}, "compare_with": first["session"]}
    again = api.call(more["tool"], {**more["arguments"], "wait_s": 30})
    assert again["diff"]["before"] == first["session"] and again["diff"]["against"] == "given"
    assert again["diff"]["test"]["n"] == [1, 3]


def test_jvms_and_attach(api, app, monkeypatch):
    from tornado_perf_core import attach as attach_mod
    from tornado_perf_core.attach import JVMProcess
    monkeypatch.setattr(attach_mod, "list_jvms", lambda env: [JVMProcess(4242, "demo.Server", False),
                                                               JVMProcess(os.getpid(), "me", False)])
    started = {}

    def fake_attach(runner, env, pid, main, tools, duration, name="", wait=False):
        started.update(pid=pid, tools=tools, duration=duration)
        session = runner.store.create("attach", kind="attach", status="completed", target={"key": "jvm", "label": main},
                                      tools=tools, config={"pid": pid})
        return session

    monkeypatch.setattr(attach_mod, "run_attach", fake_attach)
    assert [j["pid"] for j in api.call("jvms")["jvms"]] == [4242]  # not the server itself
    e = error_of(api, "attach", {"pid": os.getpid()})
    assert e["code"] == "invalid-argument" and e["valid"] == ["4242"]
    done = api.call("attach", {"pid": 4242, "goal": "java", "duration_s": 99999, "wait_s": 5})
    assert started["tools"] == ["jfr"] and started["duration"] == api.policy.max_run_seconds
    assert done["kind"] == "attach" and "async-profiler" in done.get("note", "") or "async-profiler" not in \
        api.env.tools or not api.env.tools["async-profiler"].installed
    api.policy.allow_attach = False
    assert error_of(api, "attach", {"pid": 4242})["code"] == "policy-denied"


def test_work_group_hints():
    from tornado_perf_core.agent.hints import code_hints
    import tempfile
    with tempfile.TemporaryDirectory() as tmp:
        src = Path(tmp) / "Main.java"
        src.write_text("class Main {\n  void run() {\n    WorkerGrid grid = new WorkerGrid1D(n);\n"
                       "    grid.setLocalWork(16, 1, 1);\n  }\n}\n", encoding="utf-8")
        edits = code_hints({"id": "low-occupancy"}, [Path(tmp)])["edits"]
        assert [(e["line"], e["suggested"]) for e in edits] == [(4, "grid.setLocalWork(wg, 1, 1);")]
        src.write_text("class Main {\n  void run() {\n    TornadoExecutionPlan plan = new TornadoExecutionPlan(g);\n"
                       "  }\n}\n", encoding="utf-8")
        edits = code_hints({"id": "device-idle"}, [Path(tmp)])["edits"]
        assert edits[0]["line"] == 3 and "withGridScheduler(new GridScheduler" in edits[0]["suggested"]


def test_kernel_bound_hint_points_at_the_kernel(tmp_path):
    from tornado_perf_core.agent.hints import code_hints
    (tmp_path / "MatMul.java").write_text(
        "package demo;\npublic class MatMul {\n"
        "    public static void matrixMultiplication(FloatArray a, FloatArray b, FloatArray c, int n) {\n"
        "        for (@Parallel int i = 0; i < n; i++) { }\n    }\n}\n", encoding="utf-8")
    finding = {"id": "kernel-bound", "tasks": [{"task": "s0.t0", "method": "demo.MatMul.matrixMultiplication"}]}
    hints = code_hints(finding, [tmp_path])
    [edit] = hints["edits"]
    assert edit["line"] == 3 and "KernelContext" in edit["suggested"] and hints["kernels"][0]["line"] == 3
    (tmp_path / "MatMul.java").write_text(
        "package demo;\npublic class MatMul {\n"
        "    public static void matrixMultiplication(KernelContext context, FloatArray a) {\n    }\n}\n",
        encoding="utf-8")
    [tiled] = code_hints(finding, [tmp_path])["edits"]  # already tiled with KernelContext: the next step
    assert tiled["line"] == 3 and "already tiled" in tiled["suggested"] and "simdgroup" in tiled["suggested"]
    (tmp_path / "MatMul.java").write_text(
        "package demo;\npublic class MatMul {\n"
        "    public static void matrixMultiplication(KernelContext context, FloatArray a) {\n"
        "        context.simdgroupMatrixMultiplyAccumulate(acc, ma, mb, acc);\n    }\n}\n", encoding="utf-8")
    [simd] = code_hints(finding, [tmp_path])["edits"]
    assert "with matrix operations" in simd["suggested"] and "simdgroup" not in simd["suggested"]

def test_attach_to_a_real_jvm(api, tmp_path):
    import subprocess
    if not api.env.jdk.jcmd or not api.env.jdk.java:
        pytest.skip("attach needs a JDK")
    sleeper = tmp_path / "Sleeper.java"
    sleeper.write_text("public class Sleeper { public static void main(String[] a) throws Exception "
                       "{ Thread.sleep(120_000); } }", encoding="utf-8")
    proc = subprocess.Popen([api.env.jdk.java, str(sleeper)])
    try:
        for _ in range(40):
            if proc.pid in [j["pid"] for j in api.call("jvms")["jvms"]]:
                break
            time.sleep(0.25)
        else:
            pytest.fail("the JVM is not listed")
        done = api.call("attach", {"pid": proc.pid, "goal": "java", "duration_s": 2})
        assert done["kind"] == "attach" and done["status"] == "completed", done
        assert api.sessions.get(done["session"]).tools == ["jfr"]
    finally:
        proc.kill()
        proc.wait()


SEQUENTIAL = """package demo;

public class Nbody {
    public static void step(Particle[] bodies, FloatArray pos, int n, java.util.List<Float> weights) {
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                pos.set(i, pos.get(j) + 1f); // { not a brace that counts }
            }
        }
    }

    public static void other(FloatArray a) {
        for (int k = 0; k < 4; k++) { a.set(k, 0f); }
    }
}
"""


def test_parallel_and_layout_hints(tmp_path):
    from tornado_perf_core.agent.hints import code_hints
    (tmp_path / "Nbody.java").write_text(SEQUENTIAL, encoding="utf-8")
    tasks = [{"method": "demo.Nbody.step"}]
    edits = code_hints({"id": "java-faster", "tasks": tasks}, [tmp_path])["edits"]
    assert [(e["line"], e["suggested"]) for e in edits] == [(5, "for (@Parallel int i = 0; i < n; i++) {")]
    layout = code_hints({"id": "not-accelerated", "tasks": tasks}, [tmp_path])["edits"]
    assert [e["line"] for e in layout] == [4, 4] and "bodies" in layout[0]["suggested"] \
        and "weights" in layout[1]["suggested"]  # Particle[] and List<Float>; FloatArray and int are fine
    (tmp_path / "Nbody.java").write_text(SEQUENTIAL.replace("for (int i", "for (@Parallel int i"), encoding="utf-8")
    assert code_hints({"id": "java-faster", "tasks": tasks}, [tmp_path])["edits"] == []


def test_adaptive_repetitions(api, app):
    from tornado_perf_core.runner import precise
    assert precise([1.0, 1.0, 1.0]) and not precise([1.0, 1.5]) and not precise([1.0])
    # ~0.9 s per launch: start-up noise of a few ms stays well under 1% of the mean
    steady = api.call("start_profile", {**program(app, args=["--extra-ms", "750"], repeat=2, max_repeat=6),
                                        "targets": ["ptx:2:0"], "wait_s": 60})
    adaptive = api.sessions.get(steady["session"]).passes[0]["adaptive"]
    assert adaptive["stopped"] == "precise" and steady["repetitions"] < 6  # the stand-in is steady
    noisy = api.call("start_profile", {**program(app, args=["--jitter-ms", "300"], repeat=2, max_repeat=5),
                                       "targets": ["ptx:2:0"], "wait_s": 60})
    adaptive = api.sessions.get(noisy["session"]).passes[0]["adaptive"]
    assert noisy["repetitions"] == 5 and adaptive == {"max_repetitions": 5, "target_sem": 0.01, "stopped": "limit"}
    plan = api.call("start_profile", {**program(app, repeat=2, max_repeat=6), "targets": ["ptx:2:0"], "dry_run": True})
    assert plan["launches"] == 6 and "--repeat 2 --max-repeat 6" in plan["equivalent_command"]


def test_a_sweep_compares_variants_the_program_selects_with_an_argument(api, app):
    sweep = api.call("start_profile", {**program(app), "kind": "sweep", "targets": ["ptx:2:0"],
                                       "args": ["--kernel={kernel}", "--size", "512"],
                                       "sweep": {"param": "kernel", "values": ["simd", "tiled"]}, "wait_s": 60})
    assert sweep["status"] == "completed", sweep
    rows = sweep["sweep"]["rows"]
    assert [r["value"] for r in rows] == ["simd", "tiled"] and all(r.get("fastest") == "ptx:2:0" for r in rows), rows
    assert all(r["sessions"]["ptx:2:0"] and r["kernel_ms"]["ptx:2:0"] > 0 for r in rows), rows
    # a run goal in a sweep: every value is profiled with its tools (here the generated kernels)
    kernels = api.call("start_profile", {**program(app), "kind": "sweep", "goal": "kernels", "targets": ["ptx:2:0"],
                                         "args": ["--kernel={kernel}"], "repeat": 1,
                                         "sweep": {"param": "kernel", "values": ["simd", "tiled"]}, "wait_s": 60})
    assert kernels["status"] == "completed", kernels
    point = api.sessions.get(kernels["sweep"]["rows"][0]["sessions"]["ptx:2:0"])
    assert "tornado-kernels" in point.tools


def test_per_device_locks_let_an_agent_measure_on_a_free_device(api, app, monkeypatch):
    from tornado_perf_core.measure_lock import MeasureLock
    monkeypatch.setenv("TORNADO_PERF_LOCK_SCOPE", "device")
    other = MeasureLock(api.sessions.root, "opencl:1:0")
    assert other.acquire("someone-else", wait=False)
    try:
        assert error_of(api, "start_profile", {**program(app), "targets": ["opencl:1:0"]})["code"] == "busy"
        done = api.call("start_profile", {**program(app), "targets": ["ptx:2:0"], "repeat": 1, "wait_s": 30})
        assert done["status"] == "completed", done
        assert api.sessions.get(done["session"]).environment["concurrent"][0]["device"] == "opencl-1-0"
        from tornado_perf_core.agent.errors import AgentError
        with pytest.raises(AgentError) as busy:  # an app recording may use any device: it waits
            api._check_busy(["", *(t.key for t in api.env.targets)])
        assert busy.value.code == "busy"
    finally:
        other.release()



@pytest.mark.skipif(sys.platform.startswith("win"), reason="fake nvidia-smi is a POSIX script")
def test_the_agent_sees_the_gpu_state_and_throttling(api, app, monkeypatch, tmp_path):
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    (bin_dir / "nvidia-smi").symlink_to(DATA / "fake_nvidia_smi.py")
    monkeypatch.setenv("PATH", f"{bin_dir}{os.pathsep}{os.environ['PATH']}")
    monkeypatch.setenv("FAKE_SMI_STATE", str(tmp_path / "calls"))
    done = api.call("start_profile", {**program(app), "targets": ["ptx:2:0"], "repeat": 1, "wait_s": 30})
    assert done["gpu"]["sm_clock_mhz"] == 1492.0 and done["gpu"]["throttled_s"]["sw_thermal"] >= 0.5
    assert done["gpu"]["busy_sm_clock_mhz"] == 1492.0
    assert done["gpu"]["note"].startswith("Held back while busy (thermal slowdown ")
    assert not any("held back" in w for w in done.get("warnings", []))  # a state, not a warning


def test_tool_options_through_the_agent(api, app):
    done = api.call("start_profile", {**program(app), "targets": ["ptx:2:0"], "repeat": 1, "wait_s": 30,
                                      "tool_options": {"nsight-systems": {"trace": "cuda,nvtx,osrt"}}})
    assert api.sessions.get(done["session"]).config["tool_options"] == {"nsight-systems": {"trace": "cuda,nvtx,osrt"}}
    err = error_of(api, "start_profile", {**program(app), "targets": ["ptx:2:0"],
                                          "tool_options": {"async-profiler": {"event": "cpu,file=/etc/passwd"}}})
    assert err["code"] == "invalid-argument" and "async-profiler.event" in err["valid"]
    again = api.call("rerun", {"session": done["session"], "changes": {"tool_options": {"jfr": {"settings": "default"}}},
                               "wait_s": 30})
    assert api.sessions.get(again["session"]).config["tool_options"] == {
        "nsight-systems": {"trace": "cuda,nvtx,osrt"}, "jfr": {"settings": "default"}}
