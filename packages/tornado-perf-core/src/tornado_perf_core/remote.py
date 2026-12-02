# SPDX-License-Identifier: Apache-2.0
"""Remote capture: run ``tornado-perf`` on a headless GPU server over SSH, analyze locally.

Uses the system ``ssh`` client with the user's own configuration and keys (no passwords or keys
are handled here). The toolkit's command-line part must be installed on the server
(``pip install`` of the core packages, or the Linux bundle). Sessions are copied back as a tar
stream, so nothing needs to be shared between the machines.
"""
from __future__ import annotations

import json
import shlex
import subprocess
import tarfile
from pathlib import Path

from .sessions import Session, SessionStore

SSH = "ssh"


def _remote(host: str, remote_command: str, args: list[str]) -> list[str]:
    if not host or host.startswith("-"):
        raise ValueError("Invalid remote host.")
    # ssh joins its arguments into one command line for the remote (POSIX) shell: quote every argument.
    line = remote_command + " " + " ".join(shlex.quote(a) for a in args)
    return [SSH, "-o", "BatchMode=yes", host, line]


def run_remote(host: str, args: list[str], remote_command: str = "tornado-perf", timeout: float = 7200) -> dict:
    """Run ``tornado-perf --json ARGS`` on the host and return its JSON document."""
    cmd = _remote(host, remote_command, ["--json", *args])
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout, encoding="utf-8", errors="replace")
    try:
        data = json.loads(proc.stdout)
    except json.JSONDecodeError:
        raise ValueError(f"Remote command failed on {host}: {(proc.stderr or proc.stdout).strip()[-600:]}") from None
    if "error" in data:
        raise ValueError(f"{host}: {data['error']}")
    return data


def fetch(host: str, remote_folder: str, store: SessionStore) -> Session:
    """Copy a remote session folder (and its child sessions' folders) into the local store."""
    folder = remote_folder.rstrip("/")
    parent, name = folder.rsplit("/", 1)
    _fetch_one(host, parent, name, store)
    session = store.get(name)
    session.children = store.valid_ids(session.children)
    for child in session.children:
        if not store.path(child).exists():
            _fetch_one(host, parent, child, store)
            _mark_remote(store, child, host)
    session.environment = {**session.environment, "remote_host": host}
    session.origin = f"remote:{host}"  # recorded elsewhere: re-runs show the command first
    store.save(session)
    return session


def _mark_remote(store: SessionStore, session_id: str, host: str) -> None:
    try:
        child = store.get(session_id)
    except (OSError, ValueError):
        return
    child.origin = f"remote:{host}"
    store.save(child)


def _fetch_one(host: str, parent: str, name: str, store: SessionStore) -> None:
    store.path(name)  # validates the name
    cmd = _remote(host, "tar", ["-C", parent, "-czf", "-", name])
    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    try:
        with tarfile.open(fileobj=proc.stdout, mode="r|gz") as tar:
            for member in tar:
                path = Path(member.name)
                if path.is_absolute() or ".." in path.parts or path.parts[0] != name or \
                        not (member.isfile() or member.isdir()):
                    continue  # only plain files and folders inside the session folder
                if hasattr(tarfile, "data_filter"):  # Python >= 3.11.4
                    tar.extract(member, store.root, filter="data")
                else:
                    tar.extract(member, store.root)
    finally:
        _, err = proc.communicate(timeout=600)
    if proc.returncode != 0:
        raise ValueError(f"Copying {name} from {host} failed: {err.decode(errors='replace').strip()[-400:]}")


def remote_session(host: str, args: list[str], store: SessionStore, remote_command: str = "tornado-perf") -> tuple[
        Session, dict]:
    """Run on the host, copy the resulting session here, return it with the remote JSON."""
    data = run_remote(host, args, remote_command)
    folder = data.get("folder") or ""
    if not folder:
        raise ValueError("The remote command did not produce a session.")
    return fetch(host, folder, store), data


def list_remote(host: str, remote_command: str = "tornado-perf") -> list[dict]:
    """Sessions on the host, with the folder each one lives in."""
    data = run_remote(host, ["sessions"], remote_command, timeout=120)
    return data.get("sessions", [])


def fetch_by_id(host: str, session_id: str, store: SessionStore, remote_command: str = "tornado-perf") -> Session:
    data = run_remote(host, ["sessions"], remote_command, timeout=120)
    folder = data.get("folder", "")
    if not folder:
        raise ValueError("The remote tornado-perf is too old to report its sessions folder.")
    return fetch(host, f"{folder.rstrip('/')}/{session_id}", store)
