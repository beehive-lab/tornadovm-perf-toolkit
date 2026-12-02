# SPDX-License-Identifier: Apache-2.0
from pathlib import Path

import pytest

from tornadovm_pulse import ProfileData, charts
from tornadovm_pulse.cli import main
from tornadovm_pulse.report import render_html

EXAMPLE = Path(__file__).resolve().parents[1] / "example_logs" / "prof.json"


@pytest.fixture(scope="module")
def profile():
    return ProfileData.from_file(EXAMPLE)


def test_parses_example(profile):
    assert profile.instances > 0
    assert "layer_0" in profile.task_graphs
    assert profile.devices == ["NVIDIA GeForce RTX 3070"]
    assert profile.backends == ["OPENCL"]


def test_totals_are_consistent(profile):
    totals = profile.totals()
    assert totals["task_graph_time"] > 0
    assert totals["kernel_time"] > 0
    breakdown = profile.execution_breakdown()
    assert breakdown["Kernel Time"].sum() == pytest.approx(totals["kernel_time"])


def test_csv_roundtrip(profile):
    again = ProfileData.from_text(profile.to_csv())
    assert again.totals() == pytest.approx(profile.totals())


def test_kernels_have_methods(profile):
    kernels = profile.kernels()
    assert {"Task", "METHOD", "DEVICE", "total_kernel_time"} <= set(kernels.columns)
    assert kernels["METHOD"].str.contains(r"\.").all()


def test_figures_and_report(profile, tmp_path):
    figures = charts.all_figures(profile)
    assert all(len(f.data) > 0 for f in figures.values())
    assert charts.task_graph_breakdown(profile, "layer_0").data
    html = render_html(profile)
    assert "<script" in html and "layer_0" in html
    assert main([str(EXAMPLE), "--csv", str(tmp_path / "o.csv"), "--html", str(tmp_path / "o.html")]) == 0
    assert (tmp_path / "o.csv").read_text(encoding="utf-8").startswith("Task Graph,")


def test_rejects_garbage():
    with pytest.raises(ValueError):
        ProfileData.from_text("not a profile")


def test_first_vs_warm(profile):
    fw = profile.first_vs_warm()
    assert set(fw["Task Graph"]) == set(profile.task_graphs)
    assert (fw["executions"] >= 1).all()
    assert ProfileData.from_text(profile.to_csv()).first_vs_warm().empty
