# SPDX-License-Identifier: Apache-2.0
"""One measurement at a time: runs on the same machine disturb each other's numbers (GPU, memory
bandwidth, CPU frequency). Every process that records into a session folder (the desktop app, the
command line, agent servers, either edition) takes this lock for the duration of a run.

The lock is an operating-system file lock on ``<sessions>/.measure.lock``, so it is released when a
process ends, even when it crashes. On POSIX it is an ``fcntl`` record lock, the kind Java's
``FileChannel.lock`` takes, so both editions exclude each other. ``.measure.lock.json`` says who
holds it (process, session) for the messages of those who wait.

A second lock is machine-wide, for processes with different session folders (other users, other
settings files): ``/tmp/tornado-perf-measure.lock`` (``%ProgramData%\\tornado-perf\\measure.lock`` on
Windows), created writable for everyone. ``TORNADO_PERF_MACHINE_LOCK`` names another file, or turns it
off when empty. The folder lock is always taken first, so two processes never wait for each other.
"""
from __future__ import annotations

import json
import os
import socket
import sys
import threading
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable

IS_WINDOWS = sys.platform.startswith("win")
LOCK_FILE = ".measure.lock"
INFO_FILE = ".measure.lock.json"
_THREAD_LOCKS: dict[str, threading.Lock] = {}  # file locks do not exclude threads of the same process
_GUARD = threading.Lock()


def _thread_lock(path: Path) -> threading.Lock:
    with _GUARD:
        return _THREAD_LOCKS.setdefault(str(path.resolve()), threading.Lock())


def _try_lock(fh) -> bool:
    try:
        if IS_WINDOWS:
            import msvcrt
            fh.seek(0)
            msvcrt.locking(fh.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.lockf(fh.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        return True
    except OSError:
        return False


def _unlock(fh) -> None:
    try:
        if IS_WINDOWS:
            import msvcrt
            fh.seek(0)
            msvcrt.locking(fh.fileno(), msvcrt.LK_UNLCK, 1)
        else:
            import fcntl
            fcntl.lockf(fh.fileno(), fcntl.LOCK_UN)
    except OSError:
        pass


def machine_lock_path() -> Path | None:
    """The machine-wide lock file, or None when it is turned off."""
    given = os.environ.get("TORNADO_PERF_MACHINE_LOCK")
    if given is not None:
        return Path(given) if given.strip() else None
    if IS_WINDOWS:
        return Path(os.environ.get("ProgramData") or r"C:\ProgramData") / "tornado-perf" / "measure.lock"
    return Path("/tmp/tornado-perf-measure.lock")


def _shared(path: Path) -> None:
    """Let every user open the machine-wide files (only their creator can change the mode)."""
    try:
        os.chmod(path, 0o666)
    except OSError:
        pass


class _FileLock:
    """One lock file and the file that says who holds it."""

    def __init__(self, path: Path, info: Path, shared: bool = False):
        self.path, self.info, self.shared = path, info, shared
        self._fh = None
        self._thread = None

    def holder(self) -> dict:
        try:
            data = json.loads(self.info.read_text(encoding="utf-8"))
            return data if isinstance(data, dict) else {}
        except (OSError, ValueError):
            return {}

    def acquire(self, session_id: str, wait: bool = True, on_wait: Callable[[dict], None] | None = None,
                cancelled: Callable[[], bool] = lambda: False, poll_s: float = 0.25) -> bool:
        """Take the lock (waiting while someone else measures, unless ``wait`` is False). Returns False
        when it was not taken: not waiting, or ``cancelled()`` while waiting."""
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
        except OSError:
            return True  # no folder to lock in: measure anyway
        thread_lock = _thread_lock(self.path)
        told = False
        while not thread_lock.acquire(timeout=poll_s):
            if not wait or cancelled():
                return False
            if on_wait and not told:
                on_wait(self.holder())
                told = True
        try:
            fh = open(self.path, "a+b")
        except OSError:  # e.g. another user's lock file that is not writable: measure anyway
            thread_lock.release()
            return True
        if self.shared:
            _shared(self.path)
        if IS_WINDOWS and os.path.getsize(self.path) == 0:
            fh.write(b"\0")  # msvcrt locks bytes: the file needs one
            fh.flush()
        while not _try_lock(fh):
            if not wait or cancelled():
                fh.close()
                thread_lock.release()
                return False
            if on_wait and not told:
                on_wait(self.holder())
                told = True
            time.sleep(poll_s)
        self._fh, self._thread = fh, thread_lock
        try:
            self.info.write_text(json.dumps({"pid": os.getpid(), "host": socket.gethostname(), "session": session_id,
                                             "since": datetime.now(timezone.utc).isoformat(timespec="seconds")}),
                                 encoding="utf-8")
            if self.shared:
                _shared(self.info)
        except OSError:
            pass
        return True

    def release(self) -> None:
        if self._fh is None:
            return
        try:
            if self.holder().get("pid") == os.getpid():
                self.info.unlink()
        except OSError:
            pass
        _unlock(self._fh)
        self._fh.close()
        self._fh = None
        self._thread.release()
        self._thread = None



class MeasureLock:
    """The session folder's lock, then the machine's."""

    def __init__(self, sessions_root: Path):
        self.root = Path(sessions_root)
        self.path = self.root / LOCK_FILE
        self.info = self.root / INFO_FILE
        self._parts = [_FileLock(self.path, self.info)]
        machine = machine_lock_path()
        if machine is not None and machine.resolve() != self.path.resolve():
            self._parts.append(_FileLock(machine, machine.with_name(machine.name + ".json"), shared=True))
        self._held: list[_FileLock] = []

    def holder(self) -> dict:
        for part in self._parts:
            found = part.holder()
            if found:
                return found
        return {}

    def acquire(self, session_id: str, wait: bool = True, on_wait: Callable[[dict], None] | None = None,
                cancelled: Callable[[], bool] = lambda: False, poll_s: float = 0.25) -> bool:
        """Take both locks (waiting while someone else measures, unless ``wait`` is False). Returns False
        when they were not taken: not waiting, or ``cancelled()`` while waiting."""
        told = []

        def tell(holder: dict) -> None:
            if on_wait and not told:
                told.append(True)
                on_wait(holder)

        for part in self._parts:
            if not part.acquire(session_id, wait, tell, cancelled, poll_s):
                self.release()
                return False
            self._held.append(part)
        return True

    def release(self) -> None:
        for part in reversed(self._held):
            part.release()
        self._held = []

    def busy(self) -> dict | None:
        """Who is measuring now ({} when unknown), or None when nobody is."""
        if self.acquire("", wait=False):
            self.release()
            return None
        return self.holder()


def machine_load() -> dict | None:
    """How busy the machine is just before a measurement (POSIX load average), or None."""
    try:
        load1 = os.getloadavg()[0]
    except (AttributeError, OSError):
        return None
    return {"load1": round(load1, 2), "cpus": os.cpu_count() or 1}
