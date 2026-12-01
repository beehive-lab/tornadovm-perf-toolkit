# SPDX-License-Identifier: Apache-2.0
"""Launching without the ``tornado`` launcher: plain ``java`` with TornadoVM's JVM flags, and JMH.

``tornado --printJavaFlags`` prints the JVM options the launcher would use (module path, exports,
TornadoVM properties). The launcher's own options are TornadoVM system properties underneath; the
mapping below is the one in tornado-assembly/src/bin/tornado.py.
"""
from __future__ import annotations

import os
import shlex
from functools import lru_cache

from .env.command import IS_WINDOWS, run

# tornado launcher option -> JVM system properties
FLAG_PROPERTIES = {
    "--printBytecodes": lambda v: ["-Dtornado.print.bytecodes=True"],
    "--printKernel": lambda v: ["-Dtornado.printKernel=True"],
    # silent: collect internally (log.profiler); console: print as JSON to stdout
    "--enableProfiler": lambda v: ["-Dtornado.profiler=True"] + (["-Dtornado.log.profiler=True"] if v != "console"
                                                                 else []),
    "--dumpProfiler": lambda v: ["-Dtornado.profiler=True", "-Dtornado.log.profiler=True",
                                 f"-Dtornado.profiler.dump.dir={v}"],
}
FLAGS_WITH_VALUE = {"--enableProfiler", "--dumpProfiler"}


def flags_to_properties(flags: list[str]) -> list[str]:
    props, i = [], 0
    while i < len(flags):
        flag = flags[i]
        if flag not in FLAG_PROPERTIES:
            raise ValueError(f"Cannot pass the TornadoVM launcher option {flag} to plain java.")
        value = flags[i + 1] if flag in FLAGS_WITH_VALUE and i + 1 < len(flags) else ""
        props += FLAG_PROPERTIES[flag](value)
        i += 2 if flag in FLAGS_WITH_VALUE else 1
    return props


@lru_cache(maxsize=8)
def _java_flags(launcher: tuple[str, ...], sdk: str) -> tuple[str, ...]:
    env = dict(os.environ)
    if sdk:
        env.setdefault("TORNADO_SDK", sdk)
    res = run([*launcher, "--printJavaFlags"], timeout=60, env=env)
    from .env.tornado_probe import strip_ansi
    lines = [ln.strip() for ln in strip_ansi(res.output).splitlines() if ln.strip()]
    line = next((ln for ln in reversed(lines) if " -" in ln or ln.startswith("-")), "")
    tokens = shlex.split(line, posix=not IS_WINDOWS)
    if tokens:
        exe = os.path.basename(tokens[0]).lower()
        if exe.endswith(".exe"):
            exe = exe[:-4]
        if exe == "java":
            tokens = tokens[1:]
    if not tokens:
        raise ValueError("`tornado --printJavaFlags` printed no JVM flags; use the tornado launcher instead.")
    return tuple(tokens)


def java_flags(launcher: list[str], sdk: str = "") -> list[str]:
    if not launcher:
        raise ValueError("TornadoVM launcher not found (needed to read TornadoVM's JVM flags).")
    return list(_java_flags(tuple(launcher), sdk))


def build_java_command(config, java: str, tornado_java_flags: list[str], jvm: list[str], flags: list[str],
                       args: list[str], jmh_result: str = "") -> list[str]:
    """``java <TornadoVM flags> <options> -cp CP Main args`` or a JMH benchmark run."""
    if not java:
        raise ValueError("No JDK found (java); set JAVA_HOME or choose the JDK in Settings.")
    tornado_jvm = [*tornado_java_flags, *flags_to_properties(flags), *jvm]
    if config.mode == "jmh":
        # The JMH harness forks benchmark JVMs: TornadoVM's flags go to the forks.
        return [java, "-jar", config.jar, *config.jmh_args, "-rf", "json", "-rff", jmh_result,
                "-jvmArgsAppend", " ".join(tornado_jvm)]
    command = [java, *tornado_jvm]
    if config.mode == "jar":
        command += ["-jar", config.jar]
    elif config.mode == "module":
        command += ["-m", config.module]
    else:
        if config.classpath:
            command += ["-cp", config.classpath]
        command.append(config.main_class)
    return command + args
