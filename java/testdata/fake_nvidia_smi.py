#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Stand-in for `nvidia-smi -q -d PERFORMANCE,CLOCK,POWER,TEMPERATURE` used by the tests: prints a real
RTX 5080 Laptop sample, with 2 s more of SW thermal slowdown at every call (FAKE_SMI_STATE counts calls).
`--query-gpu=... --loop-ms=N` (the sampler) prints a sample every N ms until stopped: busy (95%) with SW thermal
slowdown active, or idle with FAKE_SMI_IDLE set; the throttle counters grow either way, as on a laptop."""
import os
import sys
import time
from pathlib import Path

query = next((a for a in sys.argv if a.startswith("--query-gpu=")), None)
if query:
    if "clocks_event_reasons" in query and os.environ.get("FAKE_SMI_OLD_DRIVER"):
        print('Field "clocks_event_reasons.sw_power_cap" is not a valid field to query.', file=sys.stderr)
        sys.exit(2)
    every = int(next(a for a in sys.argv if a.startswith("--loop-ms=")).split("=")[1]) / 1000
    util = 2 if os.environ.get("FAKE_SMI_IDLE") else 95
    while True:
        print(f"00000000:01:00.0, {util}, 1492, 3090, Not Active, Active, Not Active, Not Active", flush=True)
        time.sleep(every)
if "-q" not in sys.argv:
    sys.exit(2)
import tempfile  # noqa: E402  the call count: FAKE_SMI_STATE, else per calling process in the temp folder
state = Path(os.environ.get("FAKE_SMI_STATE") or Path(tempfile.gettempdir()) / f"fake-smi-{os.getppid()}.calls")
calls = int(state.read_text()) if state.is_file() else 0
state.write_text(str(calls + 1))
text = Path(__file__).resolve().with_name("nvidia_smi_q.txt").read_text(encoding="utf-8")
before = "SW Thermal Slowdown                            : 7261020450 us"
print(text.replace(before, f"SW Thermal Slowdown                            : {7261020450 + calls * 2_000_000} us"))
