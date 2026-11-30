# SPDX-License-Identifier: Apache-2.0
"""``tornado-perf``: command-line access to discovery, runs, comparison and validation.

    tornado-perf system [--json]
    tornado-perf run --target ptx:0:0 --tool tornado-profiler --tool jfr -- -cp app.jar demo.Main 1024
    tornado-perf compare --target ptx:0:0 --target opencl:1:1 --target java -- -cp app.jar demo.Main
    tornado-perf import FILE
    tornado-perf sessions
    tornado-perf validate [--out DIR] [--module M --arg 512 --task s0.t0]
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from .comparison import compare
from .discovery import availability, discover
from .runner import Runner
from .sessions import RunConfig, SessionStore
from .settings import Settings
from .validation import DEFAULT_APP, validate, write_report

STATE_ICON = {"ready": "✔", "partial": "◐", "incompatible": "✖", "not_installed": "○"}


def _app_config(args, name: str) -> RunConfig:
    rest = list(args.app or [])
    if rest and rest[0] == "--":
        rest = rest[1:]
    cfg = RunConfig(name=name, device_tasks=args.task or [], jvm_options=args.jvm or [],
                    args_style="positional" if args.positional else "params", combine_passes=args.combine)
    if rest[:1] == ["-jar"] and len(rest) > 1:
        cfg.mode, cfg.jar, cfg.app_args = "jar", rest[1], rest[2:]
    elif rest[:1] == ["-m"] and len(rest) > 1:
        cfg.mode, cfg.module, cfg.app_args = "module", rest[1], rest[2:]
    elif rest[:1] in (["-cp"], ["-classpath"]) and len(rest) > 2:
        cfg.classpath, cfg.main_class, cfg.app_args = rest[1], rest[2], rest[3:]
    elif rest:
        cfg.main_class, cfg.app_args = rest[0], rest[1:]
    else:
        raise SystemExit("Give the application after `--`, e.g. -- -cp app.jar demo.Main 1024")
    return cfg


def cmd_system(args, settings: Settings) -> int:
    env = discover(settings)
    cards = availability(env)
    if args.json:
        print(json.dumps({"environment": env.to_dict(), "tools": [c.to_dict() for c in cards]}, indent=2))
        return 0
    hw = env.hardware
    print(f"OS        {hw.os} {hw.os_release} ({hw.arch})")
    print(f"CPU       {hw.cpu_model} — {hw.cores_physical or '?'} cores / {hw.cores_logical} threads")
    for gpu in hw.gpus:
        print(f"GPU       {gpu.name} [{gpu.vendor}]")
    print(f"TornadoVM {'%s at %s' % (env.tornado.version or '?', env.tornado.sdk) if env.tornado.found else 'not found'}")
    for err in env.tornado.errors:
        print(f"          ! {err}")
    print(f"JDK       {env.jdk.vendor} {env.jdk.version}" if env.jdk.found else "JDK       not found")
    print("\nTargets")
    for t in env.targets:
        print(f"  {t.key:<12} {t.label}  ({t.vendor} {t.device_type}{', ' + t.runtime if t.runtime else ''})")
    print("\nTools")
    for card in cards:
        version = f" {card.status.version}" if card.status.version else ""
        print(f"  {STATE_ICON[card.state]} {card.name}{version}: {card.summary}")
        if card.state == "not_installed" and card.install.get("url"):
            print(f"      install: {card.install['url']}")
    return 0


def _target(env, key):
    target = env.target(key)
    if not target:
        raise SystemExit(f"Unknown target {key!r}; run `tornado-perf system` to list targets.")
    return target


def cmd_run(args, settings: Settings) -> int:
    env = discover(settings)
    store = SessionStore(settings.sessions_path)
    session = Runner(store).start(env, _app_config(args, "cli"), _target(env, args.target),
                                  args.tool or ["tornado-profiler"], wait=True)
    print(f"{session.status}: session {session.id} ({store.path(session.id)})")
    print(json.dumps(session.summaries, indent=2, default=str)[:4000])
    return 0 if session.status == "completed" else 1


def cmd_compare(args, settings: Settings) -> int:
    env = discover(settings)
    store = SessionStore(settings.sessions_path)
    parent = Runner(store).start_comparison(env, _app_config(args, "cli"), [_target(env, k) for k in args.target],
                                            args.tool or ["tornado-profiler"], wait=True)
    result = compare([store.get(c) for c in parent.children])
    for row in result["rows"]:
        speed = f"{row['speedup']:.2f}x" if row["speedup"] else "-"
        wall = f"{row['wall_time_s']:.3f} s" if row["wall_time_s"] else "-"
        print(f"{row['label']:<50} {wall:>12} {speed:>8}  {row['status']}")
    for hint in result["hints"]:
        print(f"[{hint['level']}] {hint['target'] + ': ' if hint['target'] else ''}{hint['text']}")
    return 0


def cmd_import(args, settings: Settings) -> int:
    session = SessionStore(settings.sessions_path).import_file(Path(args.file), tool=args.tool)
    print(f"Imported into session {session.id}")
    return 0


def cmd_sessions(args, settings: Settings) -> int:
    for s in SessionStore(settings.sessions_path).list():
        print(f"{s.id:<48} {s.kind:<10} {s.status:<10} {s.name}")
    return 0


def cmd_validate(args, settings: Settings) -> int:
    env = discover(settings)
    store = SessionStore(settings.sessions_path)
    config = DEFAULT_APP
    if args.app:
        config = _app_config(args, "validation")
    report = validate(env, store, config, tools=args.tool, include_unsupported=args.include_unsupported)
    json_path, md_path = write_report(report, Path(args.out))
    print(f"Report written to {md_path} and {json_path}")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="tornado-perf", description="TornadoVM Performance Toolkit")
    parser.add_argument("--settings", type=Path, help="settings.json to use (default: per-user settings)")
    parser.add_argument("--tornado-sdk", help="TornadoVM SDK folder (overrides settings and TORNADO_SDK)")
    sub = parser.add_subparsers(dest="command", required=True)

    p = sub.add_parser("system", help="show hardware, TornadoVM devices and tool availability")
    p.add_argument("--json", action="store_true")
    p.set_defaults(func=cmd_system)

    def app_args(p):
        p.add_argument("--tool", action="append", help="tool id (repeatable), default tornado-profiler")
        p.add_argument("--task", action="append", help="graph.task to place on the target device (repeatable)")
        p.add_argument("--jvm", action="append", help="extra JVM option (repeatable)")
        p.add_argument("--positional", action="store_true", help="pass app arguments positionally, not --params")
        p.add_argument("--combine", action="store_true", help="run vendor tools in the same launch")
        p.add_argument("app", nargs=argparse.REMAINDER, help="-- -cp CP MAIN ARGS | -jar JAR ARGS | -m MODULE ARGS")

    p = sub.add_parser("run", help="run the application on one target")
    p.add_argument("--target", required=True, help="target key from `system`, e.g. ptx:0:0 or java")
    app_args(p)
    p.set_defaults(func=cmd_run)

    p = sub.add_parser("compare", help="run the application on several targets and compare")
    p.add_argument("--target", action="append", required=True)
    app_args(p)
    p.set_defaults(func=cmd_compare)

    p = sub.add_parser("import", help="import a profiler output file into a new session")
    p.add_argument("file")
    p.add_argument("--tool", help="tool that produced the file (auto-detected when omitted)")
    p.set_defaults(func=cmd_import)

    p = sub.add_parser("sessions", help="list sessions")
    p.set_defaults(func=cmd_sessions)

    p = sub.add_parser("validate", help="Phase 0: check every tool/target combination on this machine")
    p.add_argument("--out", default="validation", help="folder for the report")
    p.add_argument("--include-unsupported", action="store_true", help="also try combinations the matrix rejects")
    app_args(p)
    p.set_defaults(func=cmd_validate)

    args = parser.parse_args(argv)
    settings = Settings.load(args.settings)
    if args.tornado_sdk:
        settings.tornado_sdk = args.tornado_sdk
    return args.func(args, settings)


if __name__ == "__main__":
    sys.exit(main())
