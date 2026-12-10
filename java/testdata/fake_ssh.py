#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Stand-in for ssh in tests: runs the remote command line locally with bash (ignores the host)."""
import subprocess
import sys

args = sys.argv[1:]
while args and args[0] == "-o":
    args = args[2:]
host, line = args[0], " ".join(args[1:])
sys.exit(subprocess.call(["bash", "-c", line]))
