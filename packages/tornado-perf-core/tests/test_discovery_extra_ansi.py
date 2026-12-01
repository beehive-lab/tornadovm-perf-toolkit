# SPDX-License-Identifier: Apache-2.0
from tornado_perf_core.env.tornado_probe import parse_devices, strip_ansi

METAL = """Number of Tornado drivers: 1
Driver: Metal
  Total number of Metal devices  : 1
  Tornado device=0:0  (DEFAULT)
\tMETAL --  \x1b[33mMetal\x1b[0m -- Apple M4 Pro
\t\tGlobal Memory Size: 48.0 GB
"""


def test_colour_codes_are_removed_from_devices():
    (t,) = parse_devices(METAL)
    assert t.key == "metal:0:0" and t.is_default
    for value in (t.label, t.runtime, t.name):
        assert "\x1b" not in value and "[33m" not in value and "[0m" not in value
    assert t.runtime == "Metal" and "Apple M4 Pro" in t.label


def test_strip_ansi():
    assert strip_ansi("\x1b[1;32mOK\x1b[0m done") == "OK done"
