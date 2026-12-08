#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Stand-in for `nvidia-smi -q -d PERFORMANCE,CLOCK,POWER,TEMPERATURE` used by the tests: prints a real
RTX 5080 Laptop sample, with 2 s more of SW thermal slowdown at every call (FAKE_SMI_STATE counts calls)."""
import os
import sys
from pathlib import Path

if "-q" not in sys.argv:
    sys.exit(2)
import tempfile  # noqa: E402  the call count: FAKE_SMI_STATE, else per calling process in the temp folder
state = Path(os.environ.get("FAKE_SMI_STATE") or Path(tempfile.gettempdir()) / f"fake-smi-{os.getppid()}.calls")
calls = int(state.read_text()) if state.is_file() else 0
state.write_text(str(calls + 1))
text = Path(__file__).resolve().with_name("nvidia_smi_q.txt").read_text(encoding="utf-8")
before = "SW Thermal Slowdown                            : 7261020450 us"
print(text.replace(before, f"SW Thermal Slowdown                            : {7261020450 + calls * 2_000_000} us"))
