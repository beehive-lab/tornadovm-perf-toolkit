# SPDX-License-Identifier: Apache-2.0
from pathlib import Path

import pytest

from tornado_perf_core.compat import evaluate, install_help, load_rules
from tornado_perf_core.discovery import NOT_INSTALLED, READY, Environment, availability, discover
from tornado_perf_core.env.jdk_probe import JDKInfo, parse_java_version
from tornado_perf_core.env.os_info import parse_lspci
from tornado_perf_core.env.tool_probe import TOOLS, detect_tools
from tornado_perf_core.env.tornado_probe import TornadoInstall, parse_backend_file, parse_devices, parse_version
from tornado_perf_core.models import JAVA_BASELINE, Hardware, Target, normalize_vendor

DATA = Path(__file__).parent / "data"


def targets(name):
    return parse_devices((DATA / name).read_text(encoding="utf-8"))


def test_parse_mixed_devices():
    ts = {t.device_id: t for t in targets("devices_mixed.txt")}
    assert list(ts) == ["0:0", "1:0", "1:1", "1:2", "2:0"]
    assert (ts["0:0"].backend, ts["0:0"].vendor, ts["0:0"].device_type) == ("spirv", "intel", "gpu")
    assert ts["0:0"].is_default and ts["0:0"].runtime == "LevelZero"
    assert ts["0:0"].name == "Intel(R) Arc(TM) A770 Graphics"
    assert (ts["1:0"].backend, ts["1:0"].vendor, ts["1:0"].runtime) == ("opencl", "nvidia", "NVIDIA CUDA")
    assert (ts["1:1"].vendor, ts["1:1"].device_type) == ("intel", "cpu")
    assert (ts["1:2"].vendor, ts["1:2"].device_type) == ("amd", "gpu")
    assert (ts["2:0"].backend, ts["2:0"].vendor) == ("ptx", "nvidia")


def test_parse_pocl_cpu():
    (t,) = targets("devices_pocl.txt")
    assert (t.backend, t.vendor, t.device_type, t.runtime) == ("opencl", "amd", "cpu", "Portable Computing Language")


def test_backend_file_and_version():
    assert parse_backend_file("tornado.backends=opencl-backend,ptx-backend\n") == ["opencl", "ptx"]
    assert parse_version("version=1.1.1\nbranch=master") == "1.1.1"
    assert parse_java_version('openjdk version "21.0.4" 2024-07-16\nOpenJDK Runtime Environment Temurin')[:2] == \
        ("21.0.4", 21)
    assert parse_java_version('java version "1.8.0_402"')[1] == 8


def test_lspci_and_vendors():
    gpus = parse_lspci("01:00.0 VGA compatible controller: NVIDIA Corporation GA104 [GeForce RTX 3070]\n"
                       "00:02.0 Display controller: Intel Corporation Alder Lake-P GT2\n00:1f.3 Audio device: x")
    assert [g.vendor for g in gpus] == ["nvidia", "intel"]
    assert normalize_vendor("AMD Radeon RX 7900 XTX") == "amd"


@pytest.mark.parametrize("tool,device_id,os_name,expected", [
    ("nsight-systems", "2:0", "linux", "supported"),       # PTX on NVIDIA
    ("nsight-systems", "1:0", "linux", "partial"),         # OpenCL on NVIDIA
    ("nsight-systems", "1:2", "linux", "unsupported"),     # AMD GPU
    ("nsight-systems", "2:0", "macos", "unsupported"),
    ("vtune", "0:0", "linux", "supported"),                # SPIR-V on Intel GPU
    ("vtune", "1:1", "windows", "supported"),              # OpenCL on Intel CPU
    ("vtune", "1:0", "linux", "partial"),                  # host side only on NVIDIA
    ("rgp", "1:2", "windows", "partial"),
    ("rgp", "2:0", "linux", "unsupported"),
    ("uprof", "1:1", "linux", "partial"),                  # Intel CPU: time-based only
    ("tornado-profiler", "1:0", "macos", "supported"),
])
def test_matrix(tool, device_id, os_name, expected):
    target = next(t for t in targets("devices_mixed.txt") if t.device_id == device_id)
    assert evaluate(tool, target, os_name).status == expected


def test_matrix_baseline_and_help():
    assert evaluate("tornado-profiler", JAVA_BASELINE, "linux").status == "unsupported"
    assert evaluate("vtune", JAVA_BASELINE, "linux", host_vendor="intel").status == "supported"
    assert evaluate("uprof", JAVA_BASELINE, "linux", host_vendor="amd").status == "supported"
    assert all(install_help(t)["url"].startswith("https://") for t in
               ["nsight-systems", "vtune", "rgp", "uprof", "async-profiler", "rocprofv3", "jfr"])
    assert len(load_rules()) > 20


def _env(os_name="linux", installed=()):
    hw = Hardware(os=os_name, os_release="", arch="x86_64", cpu_model="Intel Core", cpu_vendor="intel",
                  cores_logical=8)
    tornado = TornadoInstall(found=True, targets=targets("devices_mixed.txt"))
    tools = detect_tools(os_name, JDKInfo(found=True, feature=21, version="21"), True, {})
    for tool_id in installed:
        tools[tool_id].installed = True
    return Environment(hardware=hw, tornado=tornado, jdk=JDKInfo(found=True, feature=21), tools=tools)


def test_availability_states():
    cards = {c.id: c for c in availability(_env(installed=("nsight-systems",)))}
    assert cards["tornado-profiler"].state == READY
    assert cards["nsight-systems"].state == READY
    assert cards["rgp"].state == NOT_INSTALLED
    assert cards["rgp"].install["url"]
    assert cards["nsight-systems"].to_dict()["targets"][0]["support"]["status"] in ("supported", "partial",
                                                                                      "unsupported")


def test_availability_incompatible_on_macos():
    cards = {c.id: c for c in availability(_env(os_name="macos", installed=("nsight-systems",)))}
    assert cards["nsight-systems"].state == "incompatible"


def test_discover_runs_on_this_machine():
    env = discover()
    data = env.to_dict()
    assert data["hardware"]["cores_logical"] >= 1
    assert data["targets"][-1]["key"] == "java"
    assert {t.id for t in TOOLS} <= set(data["tools"])


def test_nvidia_smi_replaces_lspci_names():
    from tornado_perf_core.env.os_info import merge_nvidia_smi
    from tornado_perf_core.models import GPUInfo
    lspci = parse_lspci("c3:00.0 VGA compatible controller: NVIDIA Corporation GB203M / GN22-X9 [GeForce RTX 5080 "
                        "Max-Q / Mobile] (rev a1)\n"
                        "c4:00.0 Display controller: Advanced Micro Devices, Inc. [AMD/ATI] Strix [Radeon 880M / "
                        "890M] (rev c1)\n")
    merged = merge_nvidia_smi(lspci, [GPUInfo(name="NVIDIA GeForce RTX 5080 Laptop GPU", vendor="nvidia",
                                              source="nvidia-smi")])
    assert [(g.vendor, g.source) for g in merged] == [("nvidia", "nvidia-smi"), ("amd", "lspci")]
    assert merge_nvidia_smi(lspci, []) == lspci
