# SPDX-License-Identifier: Apache-2.0
"""One measurement at a time: runs on the same machine disturb each other's numbers (GPU, memory
bandwidth, CPU frequency). Every process that records into a session folder (the desktop app, the
command line, agent servers, either edition) takes this lock for the duration of a run.

The lock is an operating-system file lock on ``<sessions>/.measure.lock``, so it is released when a
process ends, even when it crashes. On POSIX it is an ``fcntl`` record lock, the kind Java's
``FileChannel.lock`` takes, so both editions exclude each other. ``.measure.lock.json`` says who
holds it (process, session) for the messages of those who wait.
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


class MeasureLock:
    def __init__(self, sessions_root: Path):
        self.root = Path(sessions_root)
        self.path = self.root / LOCK_FILE
        self.info = self.root / INFO_FILE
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
        self.root.mkdir(parents=True, exist_ok=True)
        thread_lock = _thread_lock(self.path)
        told = False
        while not thread_lock.acquire(timeout=poll_s):
            if not wait or cancelled():
                return False
            if on_wait and not told:
                on_wait(self.holder())
                told = True
        fh = open(self.path, "a+b")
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
