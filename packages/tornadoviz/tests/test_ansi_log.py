# SPDX-License-Identifier: Apache-2.0
from pathlib import Path

from tornadoviz import load_log

LOG = Path(__file__).resolve().parents[1] / "tornadovm_bytecode_examples" / "tvm_bytecodes.txt"


def test_coloured_log_parses_like_plain():
    plain = LOG.read_text(encoding="utf-8")
    coloured = plain.replace("bc: ", "\x1b[32mbc:\x1b[0m ").replace("Interpreter instance", "\x1b[1mInterpreter instance\x1b[0m")
    a, b = load_log(plain), load_log(coloured)
    assert len(a.task_graphs) > 0 and len(b.task_graphs) == len(a.task_graphs)
    assert len(b.bytecode_details) == len(a.bytecode_details)
