# SPDX-License-Identifier: Apache-2.0
"""Write the command-line parity fixtures: what the Python edition's ``tornado-perf`` prints (stdout,
stderr, exit code) for help, usage errors, goals and errors in --json mode, at 80 columns and
without a TornadoVM SDK; and json.dumps of a document with the cases the CLI's JSON writer must
match. CliTest reads them.

    .venv/bin/python java/tools/make_cli_parity.py
"""
import json
import os
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "java/app/src/test/resources/parity/cli"

COMMANDS = ["system", "project", "run", "compare", "sweep", "app", "trace", "collect", "jvms", "attach", "report",
            "gate", "remote", "baseline", "goals", "rerun", "advise", "diff", "import", "sessions", "validate", "mcp", "agent"]

CASES = [["-h"], [], ["bogus"], ["--bogus", "system"], ["--json"], ["--settings"], ["goals"], ["--json", "goals"],
         ["goals", "--json"], ["run"], ["run", "--target", "java", "--repeat", "x"], ["run", "--target"],
         ["run", "--target", "java", "--lau=x"], ["run", "--target", "java", "--warmup", "1.5"],
         ["gate", "--target", "java", "--bas", "x"], ["gate", "--target", "java", "--threshold", "abc"],
         ["sessions", "delete", "--older-than", "3q"], ["sessions", "x"], ["sessions", "delete"],
         ["--json", "sessions", "delete"], ["sessions", "list", "a"], ["project", "bogus"], ["trace", "--stop", "x"],
         ["trace", "--source", "perf"], ["remote", "h"], ["remote", "-x", "list"], ["diff", "a"],
         ["attach", "--pid", "x"], ["attach", "--pid", "1", "--tool", "perf"], ["baseline", "show", "nope"],
         ["--json", "baseline", "show", "nope"], ["--json", "advise", "nope"], ["--json", "app", "record", "nope"],
         ["app", "record", "x", "--set", "novalue"], ["--json", "run", "--target", "java", "--goal", "nope", "--", "M"],
         ["run", "--target", "nope", "--", "-cp", "a", "M"], ["--json", "run", "--target", "nope", "M"],
         ["sessions"], ["--json", "sessions"], ["--json", "project", "list"], ["project", "list"],
         ["report", "x"], ["collect", "start"], ["jvms", "--command-of", "x"], ["--json", "rerun", "nope"],
         ["--json", "diff", "nope", "latest"], ["--json", "project", "show", "nope"], ["--json", "run", "--target", "java"],
         ["--json", "agent", "call"], ["--json", "agent", "call", "nope"], ["--json", "agent", "call", "goals", "{bad"],
         ["--json", "agent", "call", "start_profile", "{}"], ["--json", "agent", "call", "job_status", "{\"session\": \"x\"}"],
         ["agent", "bogus"], ["mcp", "--max-run-seconds", "x"]]
CASES += [[c, "-h"] for c in COMMANDS]

SAMPLE = {"text": "a \"quoted\" \\ path\twith\ncontrol \x01 chars, ünïcödé · → ✔ and 𝄞", "ints": [0, -1, 12345678901234],
          "floats": [0.1, 1.0, -2.5, 1e-05, 1.5e-07, 1e+16, 123456789.0, 0.30000000000000004, 1e22, 3.0e-310],
          "empty": {"list": [], "object": {}}, "nested": [{"a": None, "b": True, "c": False}, [[]]]}


def main() -> None:
    OUT.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as tmp:
        settings = Path(tmp) / "settings.json"
        settings.write_text(json.dumps({"sessions_dir": str(Path(tmp) / "sessions")}))
        env = {**os.environ, "COLUMNS": "80"}
        env.pop("TORNADO_SDK", None)
        cases = []
        for args in CASES:
            argv = ["--settings", str(settings), "--tornado-sdk", str(Path(tmp) / "no-sdk"), *args] if args[:1] != ["--settings"] else args
            r = subprocess.run([sys.executable, "-m", "tornado_perf_core.cli", *argv], capture_output=True, text=True,
                               env=env, timeout=120)
            cases.append({"args": args, "code": r.returncode, "stdout": r.stdout.replace(tmp, "{TMP}"),
                          "stderr": r.stderr.replace(tmp, "{TMP}")})
    expected = {"cases": cases, "sample": SAMPLE, "sample_dumps": json.dumps(SAMPLE, indent=2),
                "sample_compact": json.dumps(SAMPLE)}
    (OUT / "expected.json").write_text(json.dumps(expected, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUT / 'expected.json'} ({len(cases)} cases)")


if __name__ == "__main__":
    main()
