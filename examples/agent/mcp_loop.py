#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""One profiling loop through the agent API, as an AI agent would drive it, against the stand-in
TornadoVM of the tests (no GPU, no TornadoVM needed).

    python examples/agent/mcp_loop.py            # prints the transcript
    python examples/agent/mcp_loop.py --server "java/tornado-perf"   # another edition's server

It starts ``tornado-perf mcp`` as a subprocess and speaks MCP (JSON-RPC over stdin/stdout) with
the standard library only. The "program" is the stand-in launcher; its "source code" is the file
``app/demo.flags``: editing it and re-running is what a code change looks like here.

The decisions an agent would make are written out as plain code, each one taken from the previous
result (``next_actions``, findings, ``diff.significant``), so the transcript shows what the agent
sees at every step.
"""
from __future__ import annotations

import itertools
import json
import os
import queue
import shutil
import subprocess
import sys
import tempfile
import threading
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DATA = ROOT / "packages" / "tornado-perf-core" / "tests" / "data"


class McpClient:
    """A minimal MCP client over a subprocess's stdin/stdout."""

    def __init__(self, command: list[str], env: dict | None = None):
        self.proc = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                     text=True, encoding="utf-8", env=env)
        self.ids = itertools.count(1)
        self.responses: dict = {}
        self.notifications: list[dict] = []
        self.cond = threading.Condition()
        threading.Thread(target=self._read, daemon=True).start()
        threading.Thread(target=lambda: self.proc.stderr.read(), daemon=True).start()

    def _read(self):
        for line in self.proc.stdout:
            msg = json.loads(line)
            with self.cond:
                if "id" in msg and ("result" in msg or "error" in msg):
                    self.responses[msg["id"]] = msg
                else:
                    self.notifications.append(msg)
                self.cond.notify_all()

    def send(self, message: dict) -> None:
        self.proc.stdin.write(json.dumps(message) + "\n")
        self.proc.stdin.flush()

    def request(self, method: str, params: dict | None = None, timeout: float = 120, **meta) -> dict:
        mid = next(self.ids)
        params = dict(params or {})
        if meta:
            params["_meta"] = meta
        self.send({"jsonrpc": "2.0", "id": mid, "method": method, "params": params})
        with self.cond:
            if not self.cond.wait_for(lambda: mid in self.responses, timeout):
                raise TimeoutError(f"{method}: no answer in {timeout} s")
            msg = self.responses.pop(mid)
        if "error" in msg:
            raise RuntimeError(f"{method}: {msg['error']}")
        return msg["result"]

    def call(self, tool: str, arguments: dict | None = None, **meta) -> dict:
        result = self.request("tools/call", {"name": tool, "arguments": arguments or {}}, **meta)
        return result["structuredContent"]

    def close(self) -> int:
        self.proc.stdin.close()
        return self.proc.wait(30)


def stand_in(work: Path) -> tuple[Path, Path, Path]:
    """The stand-in TornadoVM SDK, settings with a private session folder, and the program folder."""
    sdk = work / "sdk"
    (sdk / "bin").mkdir(parents=True)
    for name in ("devices_mixed.txt", "bytecodes.txt"):
        shutil.copy(DATA / name, sdk / "bin" / name)
    shutil.copy(DATA / "fake_tornado.py", sdk / "bin" / "tornado.py")
    settings = work / "settings.json"
    settings.write_text(json.dumps({"sessions_dir": str(work / "sessions")}), encoding="utf-8")
    app = work / "app"
    app.mkdir()
    # The program before the change: it copies its inputs on every execution (slow transfers).
    (app / "demo.flags").write_text("--heavy-transfers --extra-ms 250\n", encoding="utf-8")
    return sdk, settings, app


def run_loop(work: Path, log=print, server: list[str] | None = None) -> dict:
    """Drive the loop; returns what each step produced (for the tests). ``server``: the command that
    starts ``tornado-perf`` (default: this checkout's Python edition)."""
    sdk, settings, app = stand_in(work)
    env = {k: v for k, v in os.environ.items() if k not in ("TORNADO_SDK", "TORNADOVM_HOME")}
    env["PYTHONPATH"] = os.pathsep.join([str(ROOT / "packages" / "tornado-perf-core" / "src"),
                                         env.get("PYTHONPATH", "")]).rstrip(os.pathsep)
    server = server or [sys.executable, "-m", "tornado_perf_core.cli"]
    client = McpClient([*server, "--settings", str(settings), "--tornado-sdk", str(sdk), "mcp",
                        "--allow-root", str(work)], env=env)
    out: dict = {}

    def show(step, data):
        log(f"\n=== {step}\n{json.dumps(data, indent=1)[:2500]}")

    try:
        init = client.request("initialize", {"protocolVersion": "2025-06-18", "capabilities": {},
                                             "clientInfo": {"name": "loop-demo", "version": "1"}})
        client.send({"jsonrpc": "2.0", "method": "notifications/initialized"})
        tools = [t["name"] for t in client.request("tools/list")["tools"]]
        show("initialize + tools/list", {"server": init["serverInfo"], "tools": tools})

        # 1. What is there?
        machine = client.call("environment")
        show("environment", {"targets": machine["targets"], "limits": machine["limits"]})
        gpu = next(t["key"] for t in machine["targets"] if t["backend"] == "ptx")

        # 2. A first look ("quick" goal), started without waiting, then polled with progress.
        program = {"app": {"classpath": str(app), "main_class": "demo.Main"}, "tasks": ["compute.mxm"], "repeat": 3}
        started = client.call("start_profile", {**program, "targets": [gpu], "goal": "quick", "wait_s": 0})
        show("start_profile quick (wait_s 0)", started)
        first = client.call("job_status", {"session": started["session"], "wait_s": 60}, progressToken="p1")
        progress = [n["params"] for n in client.notifications if n.get("method") == "notifications/progress"]
        show("job_status (result)", first)
        show("progress notifications seen", progress[-3:])
        out.update(first=first, progress=progress)

        # 3. Follow the first next action: the goal the top finding suggests.
        action = next(a for a in first["next_actions"] if a["tool"] == "start_profile")
        follow = client.call(action["tool"], {**action["arguments"], "wait_s": 60})
        show(f"next action: {action['why']}", {k: follow[k] for k in ("session", "status", "findings")})
        out["follow"] = follow

        # 4. The top finding in full: what to change in the code, and where.
        top = first["findings"][0]["id"]
        detail = client.call("findings", {"session": first["session"], "finding": top})
        show(f"findings {top}", {"methods": [t["method"] for t in detail["finding"]["tasks"]],
                                 "prompt_context": detail["finding"]["prompt_context"]})
        out["detail"] = detail

        # 5. The agent changes the code (here: the stand-in's flags) and rebuilds; then re-runs.
        (app / "demo.flags").write_text("\n", encoding="utf-8")
        after = client.call("rerun", {"session": first["session"], "wait_s": 60})
        show("rerun after the change", {k: after.get(k) for k in ("session", "status", "wall_time_s", "diff",
                                                                  "findings")})
        out["after"] = after

        # 6. Keep it if the change is beyond the noise and the finding is gone.
        if after["diff"]["significant"] and after["diff"]["wall_change"] < 0:
            out["baseline"] = client.call("baseline", {"session": after["session"], "action": "set"})
            show("baseline set", out["baseline"])

        # 7. Next question: from which input size does the GPU pay off? (a sweep with plain Java)
        sweep = client.call("start_profile", {"from_session": after["session"], "kind": "sweep", "goal": "size",
                                              "targets": ["java", gpu], "repeat": 1,
                                              "args": ["--size", "{size}"], "baseline_args": ["--sequential"],
                                              "sweep": {"values": "64,1024"}, "wait_s": 60})
        show("sweep", sweep.get("sweep", sweep))
        out["sweep"] = sweep
    finally:
        out["exit_code"] = client.close()
    return out


if __name__ == "__main__":
    import argparse
    import shlex
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--server", help="command that starts tornado-perf (default: this checkout, Python)")
    options = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="agent-loop-") as tmp:
        result = run_loop(Path(tmp), server=shlex.split(options.server) if options.server else None)
    print(f"\nserver exited with {result['exit_code']}")
