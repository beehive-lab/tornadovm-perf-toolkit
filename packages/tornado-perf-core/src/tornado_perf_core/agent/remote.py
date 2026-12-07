# SPDX-License-Identifier: Apache-2.0
"""Profiles on a remote GPU server, for the agent API: ``tornado-perf --json ...`` over the user's
own ssh (only hosts the policy allows), in the background, then the session is copied here.

The remote ``tornado-perf`` takes the remote machine's measurement lock and its own time limits.
Cancelling stops the local ssh; the remote program then ends within its time limit (ssh without a
terminal does not pass a hang-up on to it)."""
from __future__ import annotations

import json
import subprocess
import threading
import time
import uuid

from .. import remote
from ..sessions import Session, SessionStore
from .errors import AgentError

PREFIX = "remote-"


class RemoteJob:
    def __init__(self, host: str, args: list[str], command: str, store: SessionStore, total: int):
        self.id = f"{PREFIX}{uuid.uuid4().hex[:12]}"
        self.host, self.args, self.command, self.store, self.total = host, args, command, store, total
        self.proc: subprocess.Popen | None = None
        self.session: Session | None = None
        self.remote: dict = {}
        self.error: AgentError | None = None
        self.cancelled = False
        self.started = time.time()
        self.thread = threading.Thread(target=self._run, daemon=True, name=self.id)

    def start(self) -> "RemoteJob":
        self.thread.start()
        return self

    @property
    def running(self) -> bool:
        return self.thread.is_alive()

    def cancel(self) -> None:
        self.cancelled = True
        if self.proc and self.proc.poll() is None:
            self.proc.terminate()
        self.thread.join(15)

    def _run(self) -> None:
        try:
            cmd = remote._remote(self.host, self.command, ["--json", *self.args])
            self.proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
                                         encoding="utf-8", errors="replace")
            out, err = self.proc.communicate()
            if self.cancelled:
                self.error = AgentError("cannot-run", f"Cancelled; the run on {self.host} ends within its time limit.")
                return
            try:
                data = json.loads(out)
            except json.JSONDecodeError:
                self.error = AgentError("cannot-run", f"tornado-perf failed on {self.host}: "
                                        + (err or out).strip()[-600:],
                                        hint="Is tornado-perf installed there (settings: remote_command)?")
                return
            if "error" in data:
                self.error = AgentError("cannot-run", f"{self.host}: {data['error']}",
                                        details={"remote_error_code": data.get("error_code", "error")})
                return
            self.remote = data
            if not data.get("folder"):
                self.error = AgentError("cannot-run", "The remote command did not produce a session.")
                return
            self.session = remote.fetch(self.host, data["folder"], self.store)
        except (OSError, ValueError, subprocess.SubprocessError) as exc:
            self.error = AgentError("cannot-run", f"{self.host}: {exc}")
