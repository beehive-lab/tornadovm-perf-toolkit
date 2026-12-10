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


def test_bytecode_detection_with_colours():
    from tornado_perf_core.adapters.tornado_native import has_bytecodes
    text = "\x1b[1mInterpreter instance running bytecodes for:\x1b[0m METAL -- Apple M4 Pro Running in thread: main\n" \
           "\x1b[32mbc:\x1b[0m  LAUNCH task s0.t0 - mxm on METAL\n\x1b[32mbc:\x1b[0m  END\n"
    assert has_bytecodes(text)
    assert not has_bytecodes("plain application output\n")


def test_tornadovm_cuda_backend_like_ptx():
    """TornadoVM's CUDA backend (rog: RTX 5080, TornadoVM from SDKMAN): Nsight Systems and Energy
    apply as for PTX."""
    from pathlib import Path
    from types import SimpleNamespace
    from tornado_perf_core.compat import evaluate
    from tornado_perf_core.goals import availability
    from tornado_perf_core.models import JAVA_BASELINE
    text = (Path(__file__).parent / "data" / "devices_cuda_rog.txt").read_text(encoding="utf-8")
    (t,) = parse_devices(text)
    assert (t.key, t.backend, t.vendor, t.device_type, t.is_default) == ("cuda:0:0", "cuda", "nvidia", "gpu", True)
    assert t.name == "NVIDIA GeForce RTX 5080 Laptop GPU"
    assert evaluate("nsight-systems", t, "linux", "amd").status == "supported"
    rog = SimpleNamespace(targets=[t, JAVA_BASELINE], tools={}, hardware=SimpleNamespace(os="linux", cpu_vendor="amd"))
    assert availability("energy", rog)["available"] is True


def test_tornadovm_hip_backend():
    """TornadoVM's HIP backend (rog: Radeon 890M, TornadoVM 8.2.0 HIP from SDKMAN): its own backend, an AMD GPU,
    rocprofv3 for its kernels; "chip" in a name is not HIP."""
    from pathlib import Path
    from tornado_perf_core.compat import evaluate
    from tornado_perf_core.env.tornado_probe import parse_backend_file
    from tornado_perf_core.models import normalize_backend
    text = (Path(__file__).parent / "data" / "devices_hip_rog.txt").read_text(encoding="utf-8")
    (t,) = parse_devices(text)
    assert (t.key, t.backend, t.vendor, t.device_type, t.runtime) == ("hip:0:0", "hip", "amd", "gpu", "AMD HIP")
    assert t.label == "HIP 0:0 · AMD Radeon 890M Graphics"
    assert parse_backend_file("tornado.backends=hip-backend\n") == ["hip"]
    assert normalize_backend("HIPDriver") == "hip" and normalize_backend("Chip OpenCL") == "opencl"
    assert evaluate("rocprofv3", t, "linux", "amd").status == "supported"
    assert evaluate("tornado-kernels", t, "linux", "amd").status == "supported"
    assert evaluate("nsight-systems", t, "linux", "amd").status == "unsupported"


def test_the_launcher_gets_the_chosen_sdk_even_with_another_tornadovm_home():
    """The 8.x launcher reads TORNADOVM_HOME: the shell's (another install) must not win over the SDK the toolkit
    found and reports, or choosing the HIP SDK runs the CUDA one."""
    from tornado_perf_core.env.tornado_probe import launcher_env
    shell = {"TORNADOVM_HOME": "/sdk/8.1-cuda", "TORNADO_SDK": "/sdk/8.1-cuda", "PATH": "/usr/bin"}
    env = launcher_env(shell, "/sdk/8.2-hip")
    assert env["TORNADOVM_HOME"] == env["TORNADO_SDK"] == "/sdk/8.2-hip"
    assert launcher_env(shell)["TORNADOVM_HOME"] == "/sdk/8.1-cuda"  # no SDK chosen: the shell's stays
