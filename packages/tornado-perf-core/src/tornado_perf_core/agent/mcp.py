# SPDX-License-Identifier: Apache-2.0
"""A Model Context Protocol server over stdio for the agent API: ``tornado-perf mcp``.

The client (an AI agent's host: Claude Code, an IDE, ...) starts this process and talks JSON-RPC 2.0,
one message per line, on its stdin/stdout. No network port is opened. The protocol subset:

* ``initialize`` / ``notifications/initialized`` / ``ping``
* ``tools/list`` / ``tools/call``: the tools of ``tools.json``; results as ``structuredContent`` and
  as JSON text; a failed call is a result with ``isError`` and the error object
* ``resources/list`` / ``resources/templates/list`` / ``resources/read``: the goals, the environment,
  and every session's full JSON (``tornado-perf://session/{id}``) and findings
* ``notifications/progress`` while a call waits for a run (when the client sends a progressToken)
* ``notifications/cancelled``: stops *waiting* for that call; the run itself keeps going (use the
  ``cancel`` tool to stop it)

Calls run on worker threads so that a long wait does not block pings or cancellations. When stdin
closes, every running profile is stopped.
"""
from __future__ import annotations

import io
import json
import sys
import threading
from concurrent.futures import ThreadPoolExecutor

from .. import __version__
from ..advisor import advise_session
from .api import AGENT_API_VERSION, AgentApi, tool_definitions, trim
from .errors import AgentError

PROTOCOL_VERSIONS = ("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")

INSTRUCTIONS = """\
TornadoVM Performance Toolkit: profile Java programs that use TornadoVM on GPUs, CPUs and plain Java.
A profiling loop:
1. environment (devices = target keys, installed profilers, limits) and goals (what can be found out).
2. start_profile with a goal (quick first), a target and a program (project id, from_session, or app).
   It returns a session id; job_status waits and returns the result.
3. The result has a time breakdown, ranked findings and next_actions: ready-made calls of these tools
   (another goal, other devices, an input-size sweep, more repetitions). Follow them or choose.
4. To change code: findings with finding=<id> gives prompt_context, the affected Java methods and an
   example. Edit and rebuild the program, then rerun the session: the result has a before/after diff
   ('significant' says whether it beats the measurement noise; use repeat >= 3).
5. baseline set pins a good run; later runs compare with it.
One profile runs at a time; errors have a code, valid values and often a fix (a call to make instead)."""


class McpServer:
    def __init__(self, api: AgentApi, stdin=None, stdout=None, workers: int = 4):
        self.api = api
        self.stdin = stdin or sys.stdin
        self.stdout = stdout or sys.stdout
        self.write_lock = threading.Lock()
        self.pool = ThreadPoolExecutor(max_workers=workers, thread_name_prefix="mcp")
        self.cancels: dict = {}  # request id -> Event
        self.client_cancelled: set = set()  # request ids the client cancelled: no answer
        self.closing = False
        self.tools = tool_definitions()

    # --- transport --------------------------------------------------------------------------------

    def send(self, message: dict) -> None:
        line = json.dumps(message, default=str, ensure_ascii=False)
        with self.write_lock:
            try:
                self.stdout.write(line + "\n")
                self.stdout.flush()
            except (BrokenPipeError, ValueError, OSError):
                pass  # the client stopped reading

    def serve(self) -> int:
        try:
            for line in self.stdin:
                line = line.strip()
                if not line:
                    continue
                try:
                    message = json.loads(line)
                except json.JSONDecodeError:
                    self.send({"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "Parse error"}})
                    continue
                if isinstance(message, list):  # batches were removed from the protocol (2025-06-18)
                    self.send({"jsonrpc": "2.0", "id": None,
                               "error": {"code": -32600, "message": "Batches are not supported"}})
                    continue
                self.dispatch(message)
        finally:
            # stdin closed: calls in flight stop waiting and answer with what they have (a pipe may
            # still read stdout); then every run is stopped.
            self.closing = True
            for event in list(self.cancels.values()):
                event.set()
            self.pool.shutdown(wait=True)
            self.api.shutdown()
        return 0

    def dispatch(self, msg: dict) -> None:
        method, mid, params = msg.get("method"), msg.get("id"), msg.get("params") or {}
        if method is None:
            return  # a response to a request we never send
        if mid is None:  # notification
            if method == "notifications/cancelled":
                event = self.cancels.get(params.get("requestId"))
                if event:
                    self.client_cancelled.add(params.get("requestId"))
                    event.set()
            return
        if method == "tools/call":
            event = threading.Event()
            self.cancels[mid] = event
            self.pool.submit(self._call_tool, mid, params, event)
            return
        try:
            result = self.handle(method, params)
        except _RpcError as exc:
            self.send({"jsonrpc": "2.0", "id": mid, "error": {"code": exc.code, "message": str(exc)}})
            return
        except Exception as exc:  # noqa: BLE001 - never let one request end the server
            self.send({"jsonrpc": "2.0", "id": mid, "error": {"code": -32603, "message": str(exc)}})
            return
        self.send({"jsonrpc": "2.0", "id": mid, "result": result})

    # --- methods ----------------------------------------------------------------------------------

    def handle(self, method: str, params: dict) -> dict:
        if method == "initialize":
            asked = params.get("protocolVersion")
            return {"protocolVersion": asked if asked in PROTOCOL_VERSIONS else PROTOCOL_VERSIONS[0],
                    "capabilities": {"tools": {"listChanged": False}, "resources": {"listChanged": False}},
                    "serverInfo": {"name": "tornado-perf", "title": "TornadoVM Performance Toolkit",
                                   "version": __version__},
                    "instructions": INSTRUCTIONS}
        if method == "ping":
            return {}
        if method == "tools/list":
            return {"tools": self.tools}
        if method == "resources/list":
            items = [{"uri": "tornado-perf://goals", "name": "goals", "mimeType": "application/json",
                      "description": "Profiling goals"},
                     {"uri": "tornado-perf://environment", "name": "environment", "mimeType": "application/json",
                      "description": "Devices, tools and limits"}]
            for s in self.api.sessions.list()[:20]:
                items.append({"uri": f"tornado-perf://session/{s.id}", "name": s.id, "mimeType": "application/json",
                              "description": f"{s.kind} {s.status}: {s.name}"})
            return {"resources": items}
        if method == "resources/templates/list":
            return {"resourceTemplates": [
                {"uriTemplate": "tornado-perf://session/{id}", "name": "session", "mimeType": "application/json",
                 "description": "A session in full (configuration, passes, summaries, artifacts)"},
                {"uriTemplate": "tornado-perf://session/{id}/advice", "name": "advice", "mimeType": "application/json",
                 "description": "All findings of a session in full (the CLI contract's advice document)"}]}
        if method == "resources/read":
            uri = params.get("uri", "")
            return {"contents": [{"uri": uri, "mimeType": "application/json", "text": self.read_resource(uri)}]}
        raise _RpcError(-32601, f"Method not found: {method}")

    def read_resource(self, uri: str) -> str:
        prefix = "tornado-perf://"
        if not uri.startswith(prefix):
            raise _RpcError(-32602, f"Unknown resource {uri}")
        path = uri[len(prefix):].split("/")
        try:
            if path == ["goals"]:
                return json.dumps(self.api.call("goals", {}))
            if path == ["environment"]:
                return json.dumps(self.api.env.to_dict(), default=str)
            if path[0] == "session" and len(path) == 2:
                return json.dumps(self.api._session(path[1]).to_dict(), default=str)
            if path[0] == "session" and len(path) == 3 and path[2] == "advice":
                return json.dumps(advise_session(self.api.sessions, self.api._session(path[1]).id), default=str)
        except AgentError as exc:
            raise _RpcError(-32602, exc.message) from exc
        raise _RpcError(-32602, f"Unknown resource {uri}")

    def _call_tool(self, mid, params: dict, cancelled: threading.Event) -> None:
        try:
            name = params.get("name", "")
            if name not in {t["name"] for t in self.tools}:
                self.send({"jsonrpc": "2.0", "id": mid, "error": {"code": -32602, "message": f"Unknown tool: {name}"}})
                return
            token = (params.get("_meta") or {}).get("progressToken")
            progress = None
            if token is not None:
                last = {"value": None}

                def progress(done, total, message):
                    value = (done, total, message)
                    if value == last["value"]:
                        return
                    last["value"] = value
                    note = {"progressToken": token, "progress": done, "message": message}
                    if total:
                        note["total"] = total
                    self.send({"jsonrpc": "2.0", "method": "notifications/progress", "params": note})
            try:
                result = self.api.call(name, params.get("arguments") or {}, progress=progress, cancelled=cancelled)
                is_error = False
            except AgentError as exc:
                result, is_error = {"agent_api": AGENT_API_VERSION, "error": exc.to_dict()}, True
            except Exception as exc:  # noqa: BLE001
                import traceback
                traceback.print_exc(file=sys.stderr)  # stdout carries only protocol messages
                result = {"agent_api": AGENT_API_VERSION, "error": {"code": "internal", "message": str(exc),
                                                                    "retryable": False}}
                is_error = True
            result = trim(result, self.api.policy.max_output_chars)
            if mid in self.client_cancelled:
                return  # the client no longer waits for an answer
            self.send({"jsonrpc": "2.0", "id": mid, "result": {
                "content": [{"type": "text", "text": json.dumps(result, default=str)}],
                "structuredContent": result, "isError": is_error}})
        finally:
            self.cancels.pop(mid, None)
            self.client_cancelled.discard(mid)


class _RpcError(Exception):
    def __init__(self, code: int, message: str):
        super().__init__(message)
        self.code = code


def serve_stdio(api: AgentApi) -> int:
    """Serve on the real stdin/stdout; anything else printed by the process goes to stderr, so that
    stdout carries only protocol messages."""
    import signal
    out = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", newline="\n", line_buffering=False)
    stdin = io.TextIOWrapper(sys.stdin.buffer, encoding="utf-8", newline="\n")
    sys.stdout = sys.stderr
    # Terminated by the client (e.g. a timeout): end like on EOF, so the programs started for running
    # profiles (in their own process groups) are stopped too, not left running.
    for name in ("SIGTERM", "SIGHUP"):
        if hasattr(signal, name):
            signal.signal(getattr(signal, name), lambda *_: sys.exit(0))
    return McpServer(api, stdin=stdin, stdout=out).serve()
