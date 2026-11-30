#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Stand-in for a TornadoVM application started by the user's own command (for trace tests).

It behaves like a JVM regarding JAVA_TOOL_OPTIONS: prints 'Picked up JAVA_TOOL_OPTIONS', and
honours the TornadoVM profiler / bytecode / kernel properties and the JFR filename (%p).

    fake_app.py program [iterations]       run, write the outputs, exit 0
    fake_app.py server PORT                serve HTTP; every request runs one 'task graph';
                                           write the outputs on SIGTERM
"""
import http.server
import json
import os
import re
import signal
import sys
import threading
from pathlib import Path

DATA = Path(__file__).resolve().parent
opts = os.environ.get("JAVA_TOOL_OPTIONS", "")
if opts:
    print(f"Picked up JAVA_TOOL_OPTIONS: {opts}", file=sys.stderr, flush=True)
prop = lambda name: (re.search(rf"-D{re.escape(name)}=(\S+)", opts) or [None, None])[1]
jfr = re.search(r"StartFlightRecording=\S*filename=([^,\s]+)", opts)
executions = []
lock = threading.Lock()


def execute():
    with lock:
        first = not executions
        executions.append({"compute": {
            "TOTAL_TASK_GRAPH_TIME": str(3_000_000 if first else 400_000), "TOTAL_KERNEL_TIME": "100000",
            "COPY_IN_TIME": "250000", "COPY_OUT_TIME": "20000", "TOTAL_DISPATCH_KERNEL_TIME": "10000",
            "compute.mxm": {"BACKEND": "PTX", "METHOD": "demo.MatMul.matrixMultiplication", "DEVICE_ID": "0:0",
                            "DEVICE": "NVIDIA GeForce RTX 3070", "TASK_KERNEL_TIME": "100000"}}})
    text = (DATA / "bytecodes.txt").read_text(encoding="utf-8")
    if prop("tornado.dump.bytecodes.dir"):  # TornadoVM: <dir>/tornadovm_bytecodes.log, appended
        folder = Path(prop("tornado.dump.bytecodes.dir"))
        folder.mkdir(parents=True, exist_ok=True)
        with open(folder / "tornadovm_bytecodes.log", "a", encoding="utf-8") as f:
            f.write(text + "\n")
    elif prop("tornado.print.bytecodes") == "True":
        print(text, flush=True)
    if prop("tornado.printKernel") == "True":
        kernel = "__kernel void matrixMultiplication(__global float *a) { }"
        if prop("tornado.print.kernel.dir"):
            with open(prop("tornado.print.kernel.dir"), "a", encoding="utf-8") as f:
                f.write(kernel + "\n")
        else:
            print(kernel, flush=True)


def write_outputs():
    dump = prop("tornado.profiler.dump.dir")
    # TornadoVM keeps (and dumps) the profile only with tornado.log.profiler=True
    if dump and prop("tornado.profiler") == "True" and prop("tornado.log.profiler") == "True" and executions:
        Path(dump).write_text("\n\n".join(json.dumps(e, indent=4) for e in executions) + "\n", encoding="utf-8")
    if jfr:
        Path(jfr.group(1).replace("%p", str(os.getpid()))).write_bytes(b"FLR\0fake")


mode = sys.argv[1] if len(sys.argv) > 1 else "program"
if mode == "program":
    for _ in range(int(sys.argv[2]) if len(sys.argv) > 2 else 5):
        execute()
    write_outputs()
    print("done", flush=True)
    sys.exit(0)

port = int(sys.argv[2])


class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path.startswith("/work"):
            execute()
        self.send_response(200)
        self.end_headers()
        self.wfile.write(b"ok")

    def log_message(self, *args):
        pass


class FastServer(http.server.ThreadingHTTPServer):
    def server_bind(self):
        # HTTPServer.server_bind() does a reverse-DNS lookup (getfqdn) that can hang for a long time
        # on some machines (e.g. CI macOS runners); it is not needed here.
        import socketserver
        socketserver.TCPServer.server_bind(self)
        self.server_name, self.server_port = "127.0.0.1", self.server_address[1]


server = FastServer(("127.0.0.1", port), Handler)


def stop(*_):
    write_outputs()
    print("server stopped", flush=True)
    os._exit(0)


signal.signal(signal.SIGTERM, stop)
print(f"listening on {port}", flush=True)
server.serve_forever()
