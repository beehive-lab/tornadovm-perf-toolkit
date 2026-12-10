#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Local CI: what the GitHub workflows do, on your own machine, with a report.

    python3 tools/ci.py                      # every stage that applies to this machine
    python3 tools/ci.py --stages tests,gpu   # some of them
    python3 tools/ci.py --report ci-report   # writes ci-report.md and ci-report.json

Stages:
  env       machine facts: OS, CPU, Python, Java, NVIDIA GPU, TornadoVM (always runs)
  licenses  a clean environment with only the toolkit: every bundled package permissively licensed
  tests     the test suite, including the UI tests in Chromium (Playwright; no sudo needed)
  bundle    the package for this OS: Linux bundle (wheels + install.sh into a temporary HOME),
            or PyInstaller app on macOS/Windows; then `tornado-perf system` and `--self-test`
  java      1 · Java profiling of a plain Java program (no TornadoVM needed): expects the finding
            "Candidate for TornadoVM"
  gpu       2 · TornadoVM profiling on this machine's first TornadoVM device (needs a TornadoVM SDK:
            TORNADOVM_HOME or `tornado` on PATH): goals quick, kernels and energy, from the MatMul
            example; skipped without TornadoVM
  javafx    the Java/JavaFX edition (java/): build and its tests (Maven, JDK 21+), its tornado-perf
            (Java profiling of Busy.java; on TornadoVM, the MatMul example on the first device and a
            comparison with plain Java), the window's --self-test, and the jpackage app image with its
            two launchers; skipped without a JDK 21+ and Maven

Work happens in .ci/ (ignored by git) unless --work is given. Nothing is installed for the
user: the bundle goes into a temporary HOME. Exit code 1 when a stage failed.
"""
from __future__ import annotations

import argparse
import json
import os
import platform
import re
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PACKAGES = ["packages/tornadovm-pulse", "packages/tornadoviz", "packages/tornado-perf-core", "app"]
STAGES = ["env", "licenses", "tests", "bundle", "java", "gpu", "javafx"]
IS_WIN = sys.platform.startswith("win")
ANSI = re.compile(r"\x1b\[[0-9;]*[A-Za-z]")


class Stage:
    def __init__(self, name: str):
        self.name, self.status, self.notes, self.output, self.seconds = name, "PASSED", [], "", 0.0

    def to_dict(self) -> dict:
        return {"stage": self.name, "status": self.status, "seconds": round(self.seconds, 1),
                "notes": self.notes, "output_tail": self.output[-4000:]}


class Failed(Exception):
    pass


def sh(cmd: list[str], stage: Stage, timeout: float = 3600, env: dict | None = None, cwd: Path | None = None,
       check: bool = True) -> str:
    """Run a command; its output goes into the stage (the tail is shown on failure)."""
    print(f"$ {' '.join(map(str, cmd))}", flush=True)
    try:
        proc = subprocess.run([str(c) for c in cmd], capture_output=True, text=True, encoding="utf-8",
                              errors="replace", timeout=timeout, env=env, cwd=cwd or ROOT)
    except subprocess.TimeoutExpired:
        stage.output += f"\n$ {' '.join(map(str, cmd))}\n(timed out after {timeout:.0f} s)\n"
        raise Failed(f"timed out: {cmd[0]}")
    out = (proc.stdout or "") + (proc.stderr or "")
    stage.output += f"\n$ {' '.join(map(str, cmd))}\n{out}"
    if check and proc.returncode != 0:
        raise Failed(f"exit code {proc.returncode}: {' '.join(map(str, cmd[:4]))}")
    return out


def venv(path: Path, stage: Stage) -> Path:
    """A fresh virtual environment; returns its python."""
    if path.exists():
        shutil.rmtree(path)
    sh([sys.executable, "-m", "venv", path], stage)
    py = path / ("Scripts/python.exe" if IS_WIN else "bin/python")
    sh([py, "-m", "pip", "install", "--quiet", "--upgrade", "pip"], stage)
    return py


def tornado_launcher() -> str:
    home = os.environ.get("TORNADOVM_HOME") or os.environ.get("TORNADO_SDK") or ""
    cand = Path(home) / "bin" / "tornado" if home else None
    if cand and cand.exists():
        return str(cand)
    return shutil.which("tornado") or ""


# -- stages -------------------------------------------------------------------------------------

def stage_env(st: Stage, work: Path, facts: dict) -> None:
    facts.update(os=f"{platform.system()} {platform.release()}", machine=platform.machine(),
                 python=platform.python_version())
    try:
        facts["os_release"] = next((ln.split("=", 1)[1].strip('"') for ln in
                                    Path("/etc/os-release").read_text().splitlines()
                                    if ln.startswith("PRETTY_NAME=")), "")
    except OSError:
        pass
    java = sh(["java", "-version"], st, check=False) if shutil.which("java") else ""
    facts["java"] = next((ln for ln in java.splitlines() if "version" in ln), "not found")
    if shutil.which("nvidia-smi"):
        facts["gpu"] = sh(["nvidia-smi", "--query-gpu=name,driver_version,memory.total", "--format=csv,noheader"],
                          st, check=False).strip().splitlines()[-1:] or ["?"]
    launcher = tornado_launcher()
    facts["tornadovm"] = launcher or "not found"
    if launcher:
        devices = sh([launcher, "--devices"], st, timeout=180, check=False)
        facts["tornado_devices"] = [ANSI.sub("", ln).strip() for ln in devices.splitlines() if "--" in ln and "Tornado" not in ln][:8]
    if sys.version_info < (3, 10):
        raise Failed(f"Python {platform.python_version()}: the toolkit needs 3.10 or later")
    st.notes.append(", ".join(f"{k}: {v}" for k, v in facts.items() if k != "tornado_devices"))


def stage_licenses(st: Stage, work: Path, facts: dict) -> None:
    py = venv(work / "licenses-env", st)
    sh([py, "-m", "pip", "install", "--quiet", *PACKAGES], st)
    out = sh([py, "tools/check_licenses.py"], st)
    st.notes.append(out.strip().splitlines()[-1])


def stage_tests(st: Stage, work: Path, facts: dict) -> None:
    py = venv(work / "test-env", st)
    editable = [a for p in PACKAGES for a in ("-e", p)]
    sh([py, "-m", "pip", "install", "--quiet", *editable, "pytest", "pytest-timeout", "playwright"], st)
    browser = os.environ.get("PW_CHROMIUM")
    if not browser:
        sh([py, "-m", "playwright", "install", "chromium"], st, timeout=1200)  # no --with-deps: no sudo
    out = sh([py, "-m", "pytest", "-q", "-rs", "--timeout", "300", "--timeout-method", "thread",
              "-p", "no:cacheprovider"], st, timeout=3600, check=False)
    summary = [ln for ln in out.splitlines() if " passed" in ln or " failed" in ln or " error" in ln]
    st.notes.append(summary[-1].strip("= ") if summary else "no pytest summary")
    skipped = [ln for ln in out.splitlines() if ln.startswith("SKIPPED")]
    if skipped:
        st.notes.append(f"{len(skipped)} skipped: " + "; ".join(s[8:120] for s in skipped[:5]))
    if " failed" in (summary[-1] if summary else "failed") or " error" in (summary[-1] if summary else ""):
        raise Failed(summary[-1] if summary else "pytest did not finish")


def stage_bundle(st: Stage, work: Path, facts: dict) -> None:
    if sys.platform.startswith("linux"):
        system_py = shutil.which("python3", path="/usr/bin:/bin") or "python3"
        version = sh([system_py, "-c", "import sys; print('%d.%d' % sys.version_info[:2])"], st,
                     check=False).strip().splitlines()[-1:] or ["?"]
        if tuple(int(x) for x in version[0].split(".") if x.isdigit()) < (3, 10):
            st.status = "SKIPPED"
            st.notes.append(f"the Linux bundle installs into the system Python (for GTK), which is {version[0]} here; "
                            "it needs 3.10+ (Ubuntu 22.04+, Debian 12+, Fedora 36+)")
            return
        py = venv(work / "build-env", st)
        sh([py, "-m", "pip", "install", "--quiet", "build"], st)
        wheels = work / "bundle"
        if wheels.exists():
            shutil.rmtree(wheels)
        for p in PACKAGES:
            sh([py, "-m", "build", "--wheel", "--outdir", wheels, p], st, timeout=1200)
        for f in ("install.sh", "uninstall.sh"):
            shutil.copy(ROOT / "packaging" / "linux" / f, wheels / f)
        home = Path(tempfile.mkdtemp(prefix="tpk-home-", dir=work))  # never the user's own install
        env = {**os.environ, "HOME": str(home), "XDG_DATA_HOME": str(home / ".local" / "share")}
        sh(["bash", wheels / "install.sh"], st, env=env, timeout=1800)
        gtk = sh([system_py, "-c", "import gi; gi.require_version('WebKit2', '4.1')"], st, check=False)
        st.notes.append("WebKitGTK 4.1: " + ("available (the window can open)" if "Error" not in gtk
                                              and "rror" not in gtk else "missing: only the command line works"))
        bin_dir = home / ".local" / "bin"
        system = sh([bin_dir / "tornado-perf", "system"], st, env=env, timeout=300)
        st.notes.append("system: " + " | ".join(ln.strip() for ln in system.splitlines()
                                               if ln.strip().startswith(("cuda:", "ptx:", "opencl:", "spirv:",
                                                                         "metal:")))[:300])
        selftest = sh([bin_dir / "tornadovm-perf-toolkit", "--self-test"], st, env=env, timeout=300)
        if '"ok": true' not in selftest:
            raise Failed("--self-test did not report ok")
        st.notes.append("install.sh + tornado-perf system + --self-test: ok")
        return
    # macOS / Windows: the frozen app
    py = venv(work / "bundle-env", st)
    sh([py, "-m", "pip", "install", "--quiet", *PACKAGES, "pyinstaller"], st)
    sh([py, "-m", "PyInstaller", "packaging/pyinstaller/tornadovm-perf-toolkit.spec", "--noconfirm",
        "--distpath", work / "dist", "--workpath", work / "pyi-build"], st, timeout=1800)
    exe = (work / "dist" / "TornadoVM Performance Toolkit.app" / "Contents" / "MacOS" / "tornadovm-perf-toolkit"
           if sys.platform == "darwin" else work / "dist" / "TornadoVM Performance Toolkit" / "tornadovm-perf-toolkit.exe")
    selftest = sh([exe, "--self-test"], st, timeout=300)
    if '"ok": true' not in selftest:
        raise Failed("--self-test did not report ok")
    st.notes.append(f"PyInstaller app + --self-test: ok ({exe.name})")


def _cli(work: Path) -> tuple[Path, dict]:
    """tornado-perf from the test environment, with sessions in the work folder."""
    py = work / "test-env" / ("Scripts/python.exe" if IS_WIN else "bin/python")
    if not py.exists():  # the tests stage did not run: make the environment here
        stage = Stage("cli-env")
        py = venv(work / "test-env", stage)
        sh([py, "-m", "pip", "install", "--quiet", *[a for p in PACKAGES for a in ("-e", p)]], stage)
    settings = work / "settings.json"
    settings.write_text(json.dumps({"sessions_dir": str(work / "sessions")}), encoding="utf-8")
    return py, {"settings": settings}


def stage_java(st: Stage, work: Path, facts: dict) -> None:
    py, ctx = _cli(work)
    src = work / "java-profiling" / "Busy.java"
    src.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy(ROOT / "packages/tornado-perf-core/tests/data/Busy.java", src)
    out = sh([py, "-m", "tornado_perf_core.cli", "--json", "--settings", ctx["settings"], "run", "--target", "java",
              "--launcher", "plain", "--goal", "java", "--", src, "4000"], st, timeout=600, check=False)
    data = json.loads(out[out.index("{"):]) if "{" in out else {}
    ids = [f["id"] for r in data.get("advice", {}).get("runs", []) for f in r["findings"]]
    st.notes.append(f"status {data.get('session', {}).get('status')}, findings: {', '.join(ids) or 'none'}")
    if "acceleration-candidate" not in ids:
        raise Failed("no 'Candidate for TornadoVM' finding")


def stage_gpu(st: Stage, work: Path, facts: dict) -> None:
    if not tornado_launcher():
        st.status = "SKIPPED"
        st.notes.append("no TornadoVM (set TORNADOVM_HOME or put tornado on PATH)")
        return
    py, ctx = _cli(work)
    base = [py, "-m", "tornado_perf_core.cli", "--json", "--settings", ctx["settings"]]
    system = json.loads(sh([*base, "system"], st, timeout=300))
    targets = [t for t in system["environment"]["targets"] if t["backend"] != "java"]
    if not targets:
        raise Failed("TornadoVM found, but no devices")
    target = next((t for t in targets if t.get("is_default")), targets[0])
    tools = {c["id"]: c["state"] for c in system["tools"]}
    st.notes.append(f"device {target['key']} ({target['label']}); nsight-systems: {tools.get('nsight-systems')}")
    matmul = ROOT / "examples" / "matmul" / "MatMul.java"
    failures = []
    for goal, extra in (("quick", []), ("kernels", []), ("breakdown", [])):
        out = sh([*base, "run", "--target", target["key"], "--goal", goal, "--", matmul, "512", "10"], st,
                 timeout=1200, check=False)
        data = json.loads(out[out.index("{"):]) if "{" in out else {}
        s = data.get("session", {})
        arts = sorted({a["tool"] for a in s.get("artifacts", [])})
        ids = [f["id"] for r in data.get("advice", {}).get("runs", []) for f in r["findings"]]
        st.notes.append(f"{goal}: {s.get('status', 'no session')}; data: {', '.join(arts) or 'none'}; "
                        f"findings: {', '.join(ids) or 'none'}")
        if s.get("status") != "completed" or "tornado-profiler" not in arts:
            failures.append(goal)
    out = sh([*base, "compare", "--goal", "energy", "--target", "java", "--target", target["key"],
              "--baseline-arg=--sequential", "--", matmul, "512", "10"], st, timeout=1800, check=False)
    data = json.loads(out[out.index("{"):]) if "{" in out else {}
    rows = data.get("comparison", {}).get("rows", [])
    energy = {r.get("label", r.get("target", "?")): r.get("energy_j") for r in rows}
    st.notes.append(f"energy (compare): {data.get('session', {}).get('status', 'no session')}; "
                    + ", ".join(f"{k}: {v if v is None else f'{v:.3f} J'}" for k, v in energy.items()))
    if not rows:
        failures.append("energy (no rows)")
    if failures:
        raise Failed("goals without TornadoVM profiler data: " + ", ".join(failures))


def _json(out: str) -> dict:
    """The JSON document in a command's output (the JVM may print notes such as "Picked up ..." around it)."""
    try:
        return json.JSONDecoder().raw_decode(out, out.index("{"))[0] if "{" in out else {}
    except ValueError:
        return {}


def _java() -> str:
    """JAVA_HOME's java (as Maven uses it), else java on PATH."""
    home = os.environ.get("JAVA_HOME", "")
    cand = Path(home) / "bin" / ("java.exe" if IS_WIN else "java") if home else None
    return str(cand) if cand and cand.exists() else shutil.which("java") or ""


def _java_feature() -> int:
    if not _java():
        return 0
    out = subprocess.run([_java(), "-version"], capture_output=True, text=True).stderr
    m = re.search(r'version "(\d+)(?:\.(\d+))?', out)
    return 0 if not m else int(m[2]) if m[1] == "1" else int(m[1])


def _display(cmd: list) -> list:
    """Linux without a display: run a window under xvfb-run when it is installed."""
    if sys.platform.startswith("linux") and not os.environ.get("DISPLAY") and not os.environ.get("WAYLAND_DISPLAY"):
        return ["xvfb-run", "-a", *cmd] if shutil.which("xvfb-run") else []
    return cmd


def stage_javafx(st: Stage, work: Path, facts: dict) -> None:
    java_dir = ROOT / "java"
    mvn = shutil.which("mvn")
    feature = _java_feature()
    if not mvn or feature < 21:
        st.status = "SKIPPED"
        st.notes.append(f"needs JDK 21+ and Maven (java: {feature or 'not found'}, mvn: {'found' if mvn else 'not found'})")
        return
    # 1. build and test
    sh([mvn, "-B", "-q", "package"], st, timeout=3600, cwd=java_dir, check=False)
    counts = [0, 0, 0, 0]
    for report in java_dir.glob("*/target/surefire-reports/*.txt"):
        m = re.search(r"Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+)", report.read_text(errors="replace"))
        if m:
            counts = [a + int(b) for a, b in zip(counts, m.groups())]
    st.notes.append(f"tests: {counts[0]} run, {counts[1]} failed, {counts[2]} errors, {counts[3]} skipped")
    jar = java_dir / "app/target/tornado-perf-app-0.1.0.jar"
    if counts[1] or counts[2] or not jar.exists():
        raise Failed("the Java build or its tests failed")
    cp = os.pathsep.join([str(jar), str(java_dir / "app/target/lib/*")])
    settings = work / "javafx-settings.json"
    settings.write_text(json.dumps({"sessions_dir": str(work / "javafx-sessions")}), encoding="utf-8")
    launcher = tornado_launcher()
    sdk = ["--tornado-sdk", str(Path(launcher).resolve().parent.parent)] if launcher else []
    java = _java()
    cli = [java, "-cp", cp, "uk.ac.manchester.tornado.perf.app.TornadoPerf", "--json", "--settings", settings, *sdk]
    failures = []
    # 2. the command line: Java profiling of a plain Java program
    system = _json(sh([*cli, "system"], st, timeout=300))
    st.notes.append(f"tornado-perf system: {len(system.get('environment', {}).get('targets', []))} targets")
    src = work / "java-profiling" / "Busy.java"
    src.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy(ROOT / "packages/tornado-perf-core/tests/data/Busy.java", src)
    data = _json(sh([*cli, "run", "--target", "java", "--launcher", "plain", "--goal", "java", "--", src, "4000"], st,
                    timeout=600, check=False))
    ids = [f["id"] for r in data.get("advice", {}).get("runs", []) for f in r["findings"]]
    st.notes.append(f"java goal: {data.get('session', {}).get('status', 'no session')}, findings: {', '.join(ids) or 'none'}")
    if "acceleration-candidate" not in ids:
        failures.append("java goal (no 'Candidate for TornadoVM')")
    # 3. TornadoVM on this machine's first device, and a comparison with plain Java
    targets = [t for t in system.get("environment", {}).get("targets", []) if t["backend"] != "java"]
    if launcher and targets:
        target = next((t for t in targets if t.get("is_default")), targets[0])
        matmul = ROOT / "examples" / "matmul" / "MatMul.java"
        data = _json(sh([*cli, "run", "--target", target["key"], "--goal", "quick", "--", matmul, "512", "10"], st,
                        timeout=1200, check=False))
        s = data.get("session", {})
        arts = sorted({a["tool"] for a in s.get("artifacts", [])})
        st.notes.append(f"{target['key']} quick: {s.get('status') or data.get('error', 'no session')}; "
                        f"data: {', '.join(arts) or 'none'}")
        if s.get("status") != "completed" or "tornado-profiler" not in arts:
            failures.append(f"quick on {target['key']}")
        data = _json(sh([*cli, "compare", "--target", "java", "--target", target["key"], "--baseline-arg=--sequential",
                         "--", matmul, "512", "10"], st, timeout=1800, check=False))
        rows = data.get("comparison", {}).get("rows", [])
        st.notes.append("compare: " + (", ".join(f"{r['label']}: {r['status']}" for r in rows) or data.get("error", "no rows")))
        if not rows or any(r["status"] != "completed" for r in rows):
            failures.append("compare java vs " + target["key"])
    elif launcher:
        failures.append("TornadoVM found, but the Java edition lists no devices")
    else:
        st.notes.append("no TornadoVM: device runs skipped")
    # 4. the window: load the page, call the bridge
    selftest = _display([java, "-cp", cp, "uk.ac.manchester.tornado.perf.app.Launcher", "--settings", settings, "--self-test"])
    if selftest:
        out = sh(selftest, st, timeout=300, check=False)
        st.notes.append("--self-test: " + ("ok" if '"ok": true' in out or '"ok":true' in out else "FAILED"))
        if '"ok": true' not in out and '"ok":true' not in out:
            failures.append("--self-test")
    else:
        st.notes.append("--self-test skipped (no display and no xvfb-run)")
    # 5. the jpackage app image and its two launchers
    jpackage = Path(java).with_name("jpackage.exe" if IS_WIN else "jpackage")
    if jpackage.exists() or shutil.which("jpackage"):
        script = ["cmd", "/c", str(java_dir / "package.cmd")] if IS_WIN else ["bash", str(java_dir / "package.sh")]
        sh(script, st, timeout=1800, cwd=java_dir, check=False)
        image = java_dir / "target/dist"
        exe = next((p for p in image.rglob("tornado-perf.exe" if IS_WIN else "tornado-perf") if p.is_file()), None)
        if exe is None:
            failures.append("jpackage app image (no tornado-perf launcher)")
        else:
            goals = _json(sh([exe, "--json", "--settings", settings, "goals"], st, timeout=300, check=False))
            st.notes.append(f"app image: {exe.relative_to(image)} lists {len(goals.get('goals', []))} goals")
            if not goals.get("goals"):
                failures.append("packaged tornado-perf")
    else:
        st.notes.append("no jpackage: app image skipped")
    if failures:
        raise Failed("; ".join(failures))


def _escape(text: str) -> str:
    return text.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")


def annotate(facts: dict, results: list[Stage]) -> None:
    """GitHub Actions: one annotation per stage (and the machine facts), readable on the check run
    without opening the log."""
    print(f"::notice title=ci machine::{_escape(chr(10).join(f'{k}: {v}' for k, v in facts.items()))}")
    for s in results:
        text = f"{s.status} ({s.seconds:.0f} s) {' · '.join(s.notes)}"
        if s.status == "FAILED":
            print(f"::error title=ci {s.name}::{_escape(text + chr(10) + s.output[-3000:].strip())}")
        else:
            print(f"::notice title=ci {s.name}::{_escape(text)}")


RUNNERS = {"env": stage_env, "licenses": stage_licenses, "tests": stage_tests, "bundle": stage_bundle,
           "java": stage_java, "gpu": stage_gpu, "javafx": stage_javafx}


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--stages", default=",".join(STAGES), help=f"comma-separated, from {', '.join(STAGES)}")
    ap.add_argument("--work", type=Path, default=ROOT / ".ci", help="work folder (default: .ci in the repository)")
    ap.add_argument("--report", type=Path, default=None, help="report path without suffix (default: WORK/report)")
    args = ap.parse_args()
    wanted = [s.strip() for s in args.stages.split(",") if s.strip()]
    unknown = [s for s in wanted if s not in RUNNERS]
    if unknown:
        ap.error(f"unknown stages: {', '.join(unknown)}")
    if "env" not in wanted:
        wanted.insert(0, "env")
    args.work.mkdir(parents=True, exist_ok=True)
    facts: dict = {"commit": subprocess.run(["git", "rev-parse", "--short", "HEAD"], capture_output=True, text=True,
                                            cwd=ROOT).stdout.strip()}
    results = []
    for name in [s for s in STAGES if s in wanted]:
        st = Stage(name)
        if results and results[0].name == "env" and results[0].status == "FAILED":
            st.status = "SKIPPED"
            st.notes.append("the environment check failed")
            results.append(st)
            continue
        print(f"\n=== {name} ===", flush=True)
        start = time.time()
        try:
            RUNNERS[name](st, args.work, facts)
        except Failed as exc:
            st.status = "FAILED"
            st.notes.append(str(exc))
        except Exception as exc:  # noqa: BLE001 - report, carry on with the next stage
            st.status = "FAILED"
            st.notes.append(f"{type(exc).__name__}: {exc}")
        st.seconds = time.time() - start
        print(f"--- {name}: {st.status} ({st.seconds:.0f} s) {' · '.join(st.notes)}", flush=True)
        results.append(st)

    report = args.report or args.work / "report"
    lines = [f"# Local CI · {facts.get('commit', '?')} · {platform.node()}", ""]
    lines += [f"- **{k}**: {v}" for k, v in facts.items()]
    lines += ["", "| Stage | Result | Time | Notes |", "|---|---|---|---|"]
    lines += [f"| {s.name} | {s.status} | {s.seconds:.0f} s | {' · '.join(s.notes)} |" for s in results]
    for s in results:
        if s.status == "FAILED":
            lines += ["", f"## {s.name}: output (last lines)", "", "```", s.output[-4000:].strip(), "```"]
    Path(f"{report}.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    Path(f"{report}.json").write_text(json.dumps({"facts": facts, "stages": [s.to_dict() for s in results]},
                                                 indent=2), encoding="utf-8")
    if os.environ.get("GITHUB_ACTIONS"):
        annotate(facts, results)
    print(f"\nReport: {report}.md")
    print("\n".join(lines[: 6 + len(facts) + len(results)]))
    return 1 if any(s.status == "FAILED" for s in results) else 0


if __name__ == "__main__":
    raise SystemExit(main())
