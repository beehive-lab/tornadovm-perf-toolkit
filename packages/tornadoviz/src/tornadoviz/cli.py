# SPDX-License-Identifier: Apache-2.0
"""Command line: ``tornadoviz BYTECODE_LOG [--html OUT] [--csv OUT]``."""
from __future__ import annotations

import argparse
from pathlib import Path

from .report import render_html
from .visualizer import TABLE_HINT, is_table, load_log


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="tornadoviz", description="Analyze a TornadoVM bytecode log.")
    parser.add_argument("log", type=Path, help="output of a run with --printBytecodes (from TornadoVM 8.3.1: --printBytecodes=legacy)")
    parser.add_argument("--html", type=Path, help="write a self-contained HTML report")
    parser.add_argument("--csv", type=Path, help="write the bytecode operations as CSV")
    args = parser.parse_args(argv)

    text = args.log.read_text(encoding="utf-8", errors="replace")
    if is_table(text):
        parser.error(TABLE_HINT)
    viz = load_log(text)
    for key, value in viz.summary_metrics().items():
        print(f"  {key:<13} {value:,}")
    if args.csv:
        viz.get_detailed_bytecode_view().to_csv(args.csv, index=False)
        print(f"CSV written to {args.csv}")
    if args.html:
        args.html.write_text(render_html(viz, title=f"TornadoViz: {args.log.name}"), encoding="utf-8")
        print(f"HTML report written to {args.html}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
