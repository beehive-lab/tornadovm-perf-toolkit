# SPDX-License-Identifier: Apache-2.0
"""Data-driven compatibility matrix (matrix.toml) and install guidance (install_help.toml)."""
from .matrix import Support, evaluate, install_help, load_rules

__all__ = ["Support", "evaluate", "install_help", "load_rules"]
