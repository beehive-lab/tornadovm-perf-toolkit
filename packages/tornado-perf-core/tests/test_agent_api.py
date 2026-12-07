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


@pytest.mark.skipif(sys.platform.startswith("win"), reason="process ids")
def test_runs_of_other_processes(api, app):
    import subprocess
    other = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(60)"])
    try:
        live = _running_elsewhere(api, other.pid)
        status = api.call("job_status", {"session": live.id, "wait_s": 0})
        assert status["status"] == "running" and status["elsewhere"] and str(other.pid) in status["note"]
        e = error_of(api, "start_profile", {**program(app), "targets": ["java"], "wait_s": 0})
        assert e["code"] == "busy" and live.id in e["valid"]  # one profile at a time, across processes
        assert error_of(api, "cancel", {"session": live.id})["code"] == "not-finished"
        assert error_of(api, "findings", {"session": live.id})["code"] == "not-finished"
    finally:
        other.kill()
        other.wait()
    assert api.call("job_status", {"session": live.id, "wait_s": 0})["status"] == "interrupted"  # its owner died
    assert api.call("start_profile", {**program(app), "targets": ["java"], "wait_s": 30})["status"] == "completed"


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
    f.write_text('[agent]\nmax_concurrent = 2\nallowed_roots = ["."]\n', encoding="utf-8")
    p = Policy.load(f, max_run_seconds=30)
    assert p.max_concurrent == 2 and p.max_run_seconds == 30 and Path(p.allowed_roots[0]).is_absolute()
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
    assert main([*base, "agent", "call", "start_profile", args]) == 1  # no --allow-root: denied
    out = json.loads(capsys.readouterr().out)
    assert out["contract"] == 1 and out["error"] and out["error_detail"]["code"] == "policy-denied"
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


def test_end_to_end_loop_over_stdio(tmp_path):
    """examples/agent/mcp_loop.py: a quick profile, the suggested next goal, the finding in full, a code
    change verified by a re-run (before/after), a baseline, and an input-size sweep."""
    spec = importlib.util.spec_from_file_location("mcp_loop", ROOT / "examples" / "agent" / "mcp_loop.py")
    loop = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(loop)
    out = loop.run_loop(tmp_path, log=lambda *_: None)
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
