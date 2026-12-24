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
    assert metrics["executions"] > 0 and metrics["operations"] > 0
    assert all(fig is not None for fig in figures(viz).values())


def test_known_log():
    viz = load_log((EXAMPLES[0].parent / "tvm_bytecodes.txt").read_text(encoding="utf-8"))
    assert viz.summary_metrics()["executions"] == 3
    assert {g.device for g in viz.task_graphs} == {"PTX -- NVIDIA GeForce RTX 3070"}
    assert viz.dependency_graph.number_of_edges() >= 1


def test_empty_log_has_no_graphs():
    viz = load_log("nothing here")
    assert viz.summary_metrics()["executions"] == 0
    assert viz.dependency_graph_figure() is not None


def test_cli(tmp_path):
    log = EXAMPLES[0].parent / "tvm_bytecodes.txt"
    assert main([str(log), "--html", str(tmp_path / "r.html"), "--csv", str(tmp_path / "r.csv")]) == 0
    assert "<script" in (tmp_path / "r.html").read_text(encoding="utf-8")
    assert render_html(load_log(log.read_text(encoding="utf-8")))


def test_counts_separate_task_graphs_from_executions():
    """One task graph with one task, executed 5 times: 5 blocks in the log."""
    block = ("Interpreter instance running bytecodes for: METAL -- Apple M4 Pro Running in thread: main\n"
             "bc:  ALLOC uk.ac.manchester.tornado.api.types.arrays.FloatArray@1a on METAL , size=64, batchSize=0\n"
             "bc:  LAUNCH  task s0.t0 - matrixMultiplication on METAL, numThreadBatch=0, offset=0 [event list=0]\n"
             "bc:  BARRIER  event-list 1\n"
             "bc:  END\n")
    m = load_log(block * 5).summary_metrics()
    assert (m["task graphs"], m["executions"], m["tasks"], m["kernel launches"]) == (1, 5, 1, 5)
    assert m["operations"] == 15 and m["operations per execution"] == 3  # END closes a block, not counted


def test_the_table_layout_of_newer_tornadovm_is_refused_with_a_hint(tmp_path, capsys):
    log = tmp_path / "table.log"
    log.write_text("\x1b[2m\u256d\u2500 \x1b[0m\x1b[1mTornadoVM bytecodes\x1b[0m\x1b[2m \u00b7 plan 1 \u00b7 \x1b[0ms0\n", encoding="utf-8")
    with pytest.raises(SystemExit):
        main([str(log)])
    assert "--printBytecodes=legacy" in capsys.readouterr().err
