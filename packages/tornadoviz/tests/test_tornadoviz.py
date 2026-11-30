# SPDX-License-Identifier: Apache-2.0
from pathlib import Path

import pytest

from tornadoviz import load_log
from tornadoviz.cli import main
from tornadoviz.report import figures, render_html

EXAMPLES = sorted((Path(__file__).resolve().parents[1] / "tornadovm_bytecode_examples").glob("*.txt"))


@pytest.mark.parametrize("path", EXAMPLES, ids=lambda p: p.stem)
def test_parses_examples(path):
    viz = load_log(path.read_text(encoding="utf-8"))
    metrics = viz.summary_metrics()
    assert metrics["graphs"] > 0 and metrics["operations"] > 0
    assert all(fig is not None for fig in figures(viz).values())


def test_known_log():
    viz = load_log((EXAMPLES[0].parent / "tvm_bytecodes.txt").read_text(encoding="utf-8"))
    assert viz.summary_metrics()["graphs"] == 3
    assert {g.device for g in viz.task_graphs} == {"PTX -- NVIDIA GeForce RTX 3070"}
    assert viz.dependency_graph.number_of_edges() >= 1


def test_empty_log_has_no_graphs():
    viz = load_log("nothing here")
    assert viz.summary_metrics()["graphs"] == 0
    assert viz.dependency_graph_figure() is not None


def test_cli(tmp_path):
    log = EXAMPLES[0].parent / "tvm_bytecodes.txt"
    assert main([str(log), "--html", str(tmp_path / "r.html"), "--csv", str(tmp_path / "r.csv")]) == 0
    assert "<script" in (tmp_path / "r.html").read_text(encoding="utf-8")
    assert render_html(load_log(log.read_text(encoding="utf-8")))
