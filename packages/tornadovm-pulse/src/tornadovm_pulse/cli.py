# SPDX-License-Identifier: Apache-2.0
"""Command line: ``tornadovm-pulse PROFILE [--csv OUT] [--html OUT] [--unit ms]``."""
from __future__ import annotations

import argparse
from pathlib import Path

from .analysis import TIME_FACTORS, ProfileData, convert_time
from .report import render_html


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="tornadovm-pulse", description="Analyze TornadoVM profiler output.")
    parser.add_argument("profile", type=Path, help="--dumpProfiler output (JSON) or a TornadoVMPulse CSV")
    parser.add_argument("--csv", type=Path, help="write per-metric statistics as CSV")
    parser.add_argument("--html", type=Path, help="write a self-contained HTML report")
    parser.add_argument("--unit", choices=sorted(TIME_FACTORS), default="ms")
    args = parser.parse_args(argv)

    profile = ProfileData.from_file(args.profile)
    print(f"{len(profile.task_graphs)} task graphs, devices: {', '.join(profile.devices) or 'n/a'}")
    for key, value in profile.totals().items():
        shown = f"{convert_time(value, args.unit):,.3f} {args.unit}" if key.endswith("_time") else f"{value:,.0f}"
        print(f"  {key:<16} {shown}")
    if args.csv:
        args.csv.write_text(profile.to_csv(), encoding="utf-8")
        print(f"CSV written to {args.csv}")
    if args.html:
        args.html.write_text(render_html(profile, title=f"TornadoVMPulse: {args.profile.name}", unit=args.unit),
                             encoding="utf-8")
        print(f"HTML report written to {args.html}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
