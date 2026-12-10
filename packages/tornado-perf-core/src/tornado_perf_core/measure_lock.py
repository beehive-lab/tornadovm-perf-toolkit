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

``TORNADO_PERF_LOCK_SCOPE=device`` (opt-in, for machines with several GPUs) takes both locks per
device instead (``.measure-cuda-0-0.lock``, ``/tmp/tornado-perf-measure-cuda-0-0.lock``): runs on
different devices then measure at the same time. They still share the CPU, memory and PCIe, so each
session records the measurements that overlapped it (``environment.concurrent``) and ``diff`` says so.
Each per-device measurement writes its start and end to ``.measure-overlaps.jsonl`` in the session
folder, so a run also learns of one that started and finished while it ran (a lock only shows who
measures at the moment it is looked at).
"""
from __future__ import annotations

import json
import os
import re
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
OVERLAP_LOG = ".measure-overlaps.jsonl"  # per-device measurements: {device, session, start} and {..., end}
OVERLAP_KEEP_S = 24 * 3600  # older entries are dropped when the log grows
OVERLAP_MAX_BYTES = 256 * 1024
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


def lock_scope() -> str:
    """machine (the default): one measurement at a time on this machine; device: one per device."""
    return "device" if os.environ.get("TORNADO_PERF_LOCK_SCOPE", "").strip().lower() == "device" else "machine"


def _device_name(device: str) -> str:
    return re.sub(r"[^A-Za-z0-9_.]+", "-", device or "").strip("-") or "host"


def _with_device(path: Path, device: str) -> Path:
    return path.with_name(f"{path.stem}-{device}{path.suffix}")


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

    def probe(self) -> dict | None:
        """Is someone measuring? Without waiting, keeping the lock or writing who holds it: None when
        free, else the holder ({} when it does not say). A lock file this user cannot open (another
        user's) is judged by its holder file, which a holder removes when it releases the lock."""
        thread_lock = _thread_lock(self.path)
        if not thread_lock.acquire(blocking=False):
            return self.holder()  # a thread of this process holds it
        try:
            try:
                fh = open(self.path, "r+b")
            except FileNotFoundError:
                return None
            except OSError:
                return self.holder() or None
            try:
                if _try_lock(fh):
                    _unlock(fh)
                    return None
                return self.holder()
            finally:
                fh.close()
        finally:
            thread_lock.release()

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
    """The session folder's lock, then the machine's; per device with TORNADO_PERF_LOCK_SCOPE=device
    (``device``: a target key; "" for recordings of apps, which run on whatever device the app picks:
    with ``devices``, the machine's device keys, they take the "host" lock and every device's)."""

    def __init__(self, sessions_root: Path, device: str = "", devices: list[str] | None = None):
        self.root = Path(sessions_root)
        self.device = _device_name(device) if lock_scope() == "device" else ""
        self.path = self.root / LOCK_FILE
        self.machine = machine_lock_path()
        if self.device:
            self.path = _with_device(self.path, self.device)
            self.machine = _with_device(self.machine, self.device) if self.machine is not None else None
        self.info = self.path.with_name(self.path.name + ".json")
        self._parts = self._pair(self.path, self.machine)
        if self.device == "host" and devices:  # in a fixed order: runs that take one device never deadlock with it
            base = machine_lock_path()
            for name in sorted({_device_name(d) for d in devices} - {"host"}):
                self._parts += self._pair(_with_device(self.root / LOCK_FILE, name),
                                          _with_device(base, name) if base is not None else None)
        self._own = {part.path.resolve() for part in self._parts}
        self._held: list[_FileLock] = []
        self._session, self._since = "", 0.0  # while held with a device: whose measurement, since when (epoch s)

    @staticmethod
    def _pair(folder: Path, machine: Path | None) -> list[_FileLock]:
        parts = [_FileLock(folder, folder.with_name(folder.name + ".json"))]
        if machine is not None and machine.resolve() != folder.resolve():
            parts.append(_FileLock(machine, machine.with_name(machine.name + ".json"), shared=True))
        return parts

    def others(self, session_id: str = "") -> list[dict]:
        """With per-device locks: the measurements running now on other devices ({device, session}).
        Empty with the machine-wide lock, where nothing else measures at the same time."""
        if not self.device:
            return []
        found: dict[str, dict] = {}
        stem = Path(LOCK_FILE)
        candidates = list(self.root.glob(f"{stem.stem}-*{stem.suffix}"))
        if self.machine is not None:
            base = machine_lock_path()
            candidates += list(base.parent.glob(f"{base.stem}-*{base.suffix}")) if base is not None else []
        for path in candidates:
            if path.resolve() in self._own:
                continue
            device = path.stem.split("-measure-", 1)[-1] if "-measure-" in path.stem else path.stem.split("-", 1)[-1]
            holder = _FileLock(path, path.with_name(path.name + ".json")).probe()
            if holder is None:
                continue
            session = holder.get("session") or "?"
            if session != session_id:
                found.setdefault(session, {"device": device, "session": session})
        if self._since:  # and those that started, and maybe ended, while this one ran
            for other in self._overlapped(session_id or self._session, self._since):
                found.setdefault(other["session"], other)
        return sorted(found.values(), key=lambda o: (o["device"], o["session"]))

    def _log(self, entry: dict) -> None:
        """Append to the overlap log (one short line: appends from several processes do not mix); when
        it has grown, keep only the last day's entries."""
        path = self.root / OVERLAP_LOG
        try:
            if path.is_file() and path.stat().st_size > OVERLAP_MAX_BYTES:
                keep = [ln for ln in path.read_text(encoding="utf-8", errors="replace").splitlines()
                        if _entry_time(ln) >= time.time() - OVERLAP_KEEP_S]
                path.write_text("".join(ln + "\n" for ln in keep), encoding="utf-8")
            with open(path, "a", encoding="utf-8") as fh:
                fh.write(json.dumps(entry, separators=(",", ":")) + "\n")
        except OSError:
            pass  # the log only adds notes; a measurement never fails for it

    def _overlapped(self, session_id: str, since: float) -> list[dict]:
        """Measurements on other devices whose time overlapped [since, now], from the overlap log. One
        without an end that no longer holds its lock ended without saying so (a crash): it counts only if
        it started after ``since``."""
        try:
            lines = (self.root / OVERLAP_LOG).read_text(encoding="utf-8", errors="replace").splitlines()
        except OSError:
            return []
        runs: dict[str, dict] = {}
        for line in lines:
            try:
                e = json.loads(line)
            except ValueError:
                continue
            if not isinstance(e, dict) or not e.get("session") or e.get("session") == session_id \
                    or e.get("device") == self.device:
                continue
            run = runs.setdefault(e["session"], {"device": e.get("device", "?"), "start": None, "end": None})
            if "start" in e:
                run["start"] = e["start"]
            if "end" in e:
                run["end"] = e["end"]
        out = []
        for session, run in runs.items():
            start, end = run["start"], run["end"]
            if start is None:
                continue
            if end is None and not self._still_measuring(run["device"], session) and start < since:
                continue
            if start <= time.time() and (end is None or end >= since):
                out.append({"device": run["device"], "session": session})
        return out

    def _still_measuring(self, device: str, session: str) -> bool:
        path = _with_device(self.root / LOCK_FILE, device)
        holder = _FileLock(path, path.with_name(path.name + ".json")).probe()
        return bool(holder) and holder.get("session") == session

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
        if self.device:
            self._session, self._since = session_id, time.time()
            self._log({"device": self.device, "session": session_id, "start": round(self._since, 3)})
        return True

    def release(self) -> None:
        if self._since and self._held:
            self._log({"device": self.device, "session": self._session, "end": round(time.time(), 3)})
        self._session, self._since = "", 0.0
        for part in reversed(self._held):
            part.release()
        self._held = []

    def busy(self) -> dict | None:
        """Who is measuring now ({} when unknown), or None when nobody is. Only looks: it neither keeps
        the locks nor writes who holds them, so it never makes a measurement wait or look busy."""
        for part in self._parts:
            holder = part.probe()
            if holder is not None:
                return holder or self.holder()
        return None


def _entry_time(line: str) -> float:
    try:
        e = json.loads(line)
        return float(e.get("end", e.get("start", 0)))
    except (ValueError, TypeError, AttributeError):
        return 0.0


def machine_load() -> dict | None:
    """How busy the machine is just before a measurement (POSIX load average), or None."""
    try:
        load1 = os.getloadavg()[0]
    except (AttributeError, OSError):
        return None
    return {"load1": round(load1, 2), "cpus": os.cpu_count() or 1}
