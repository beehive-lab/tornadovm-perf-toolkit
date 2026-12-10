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
def _printed_command(launcher: tuple[str, ...], sdk: str, java_home: str) -> tuple[str, ...]:
    """The java command line ``tornado --printJavaFlags`` prints (java executable first, when it
    prints one), asked with the JDK the toolkit reports (``java_home``), as every launch is: the
    launcher starts $JAVA_HOME/bin/java. ``java_home`` is part of the cache key."""
    from .env.tornado_probe import launcher_env
    res = run([*launcher, "--printJavaFlags"], timeout=60, env=launcher_env(os.environ, sdk, java_home))
    from .env.tornado_probe import strip_ansi
    lines = [ln.strip() for ln in strip_ansi(res.output).splitlines() if ln.strip()]
    line = next((ln for ln in reversed(lines) if " -" in ln or ln.startswith("-")), "")
    return tuple(shlex.split(line, posix=not IS_WINDOWS))


def _is_java(token: str) -> bool:
    return os.path.basename(token).lower() in ("java", "java.exe")


def _java_flags(launcher: tuple[str, ...], sdk: str, java_home: str = "") -> tuple[str, ...]:
    tokens = _printed_command(launcher, sdk, java_home or os.environ.get("JAVA_HOME", ""))
    if tokens and _is_java(tokens[0]):
        tokens = tokens[1:]
    if not tokens:
        raise ValueError("`tornado --printJavaFlags` printed no JVM flags; use the tornado launcher instead.")
    return tuple(tokens)


def java_flags(launcher: list[str], sdk: str = "", java_home: str = "") -> list[str]:
    """TornadoVM's JVM flags; ``java_home``: the JDK the toolkit reports (else the shell's JAVA_HOME)."""
    if not launcher:
        raise ValueError("TornadoVM launcher not found (needed to read TornadoVM's JVM flags).")
    return list(_java_flags(tuple(launcher), sdk, java_home))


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


def check_main_class(config) -> list[str]:
    """Before launching ``-cp CP Main``: is ``Main`` on the classpath? Returns problems in words
    (empty when the class is found, or when this cannot be checked, e.g. module or own command)."""
    import zipfile
    from pathlib import Path
    if getattr(config, "mode", "classpath") != "classpath" or not config.main_class or not config.classpath:
        return []
    if getattr(config, "launcher", "tornado") != "plain":
        return []  # the tornado launcher adds TornadoVM's own jars: the class may come from there
    base = Path(os.path.expanduser(config.working_dir)) if config.working_dir else Path.cwd()
    rel = config.main_class.replace(".", "/") + ".class"
    simple = rel.rsplit("/", 1)[-1]
    package_depth = rel.count("/")
    looked, hints = [], []
    for entry in [e for e in config.classpath.split(os.pathsep) if e.strip()]:
        path = Path(os.path.expanduser(entry.strip()))
        path = path if path.is_absolute() else base / path
        candidates = sorted(path.parent.glob("*.jar")) if path.name == "*" else [path]
        for p in candidates:
            if p.is_dir():
                if (p / rel).is_file():
                    return []
                looked.append(f"{p} (folder)")
                if (p / simple).is_file() and package_depth:  # the package folder instead of its root
                    root = p.parents[package_depth - 1] if package_depth <= len(p.parents) else p
                    hints.append(f"{p} is the package folder; the classpath needs its root: {root}")
                else:
                    found = next(iter(p.rglob(rel.rsplit('/', 1)[-1])), None) if p.exists() else None
                    if found is not None and str(found).replace(os.sep, "/").endswith(rel):
                        root = Path(str(found)[: -len(rel)].rstrip("/\\"))
                        hints.append(f"the class is under {p}: use {root} as the classpath")
            elif p.is_file() and p.suffix.lower() in (".jar", ".zip"):
                try:
                    with zipfile.ZipFile(p) as z:
                        if rel in z.namelist():
                            return []
                except (OSError, zipfile.BadZipFile):
                    pass
                looked.append(f"{p} (JAR)")
            else:
                looked.append(f"{p} (does not exist)")
    message = (f"{config.main_class} is not on the classpath: no {rel} in "
               + "; ".join(looked or ["(no entries)"]) + ". ")
    if hints:
        message += " ".join(h[0].upper() + h[1:] + "." for h in hints) + " "
    else:
        where = (f"the folder that contains the top package folder ({rel.split('/')[0]}/)" if package_depth
                 else f"the folder that contains {simple}")
        message += (f"The classpath must name {where}, e.g. target/classes, or a JAR with the class; compile "
                    "first (mvn package, gradle build or javac -d DIR), or choose the .java file itself "
                    "(Java file…). ")
    if any(not Path(os.path.expanduser(e.strip())).is_absolute() for e in config.classpath.split(os.pathsep)
           if e.strip()) and not config.working_dir:
        message += (f"Relative paths are read from {base}; use absolute paths or set the working directory "
                    "(Advanced).")
    return [message.strip()]


_PACKAGE = __import__("re").compile(r"^\s*package\s+([\w.]+)\s*;", __import__("re").M)


def _jdk_tool(env, name: str) -> str:
    import shutil
    from pathlib import Path
    home = getattr(env.jdk, "home", "") if env is not None else ""
    for cand in ([Path(home) / "bin" / name, Path(home) / "bin" / f"{name}.exe"] if home else []):
        if cand.is_file():
            return str(cand)
    return shutil.which(name) or ""


def class_name_of(class_file, env=None) -> str:
    """The fully qualified name of a compiled class (``javap`` prints ``public class a.b.C ...``)."""
    import re
    javap = _jdk_tool(env, "javap")
    if not javap:
        raise ValueError("javap (part of the JDK) was not found: set the JDK in Settings.")
    res = run([javap, str(class_file)], timeout=60)
    match = re.search(r"\b(?:class|interface|enum|record)\s+([\w.$]+)", res.output)
    if not match:
        raise ValueError(f"Could not read the class name of {class_file}: {res.output.strip()[-300:]}")
    return match.group(1)


def java_major(java: str) -> int:
    """Feature version of a java/javac executable (``openjdk version "25.0.1"``, ``javac 27`` -> 25, 27);
    0 when unknown."""
    import re
    if not java or not os.path.exists(java):
        return 0
    res = run([java, "-version"], timeout=60)
    match = re.search(r'(?:version\s+"|javac\s+)(\d+)(?:\.(\d+))?', res.output)
    if not match:
        return 0
    major = int(match.group(1))
    return int(match.group(2) or 0) if major == 1 else major  # "1.8.0" -> 8


MIN_TORNADO_JAVA = 21  # TornadoVM runs on JDK 21 and later


def runtime_java(config, env) -> str:
    """The java executable that will run the program: the JDK of the toolkit for plain java and
    'java + TornadoVM flags', the one the tornado launcher starts otherwise."""
    if config.launcher in ("plain", "java") or env is None or not env.tornado.launcher:
        return getattr(env.jdk, "java", "") if env is not None else ""
    # the JDK the toolkit reports: every launch gets it as JAVA_HOME (env.tornado_probe.launcher_env)
    java_home = getattr(env.jdk, "home", "") or os.environ.get("JAVA_HOME", "")
    tokens = _printed_command(tuple(env.tornado.launcher), env.tornado.sdk or "", java_home)
    printed = tokens[0] if tokens and _is_java(tokens[0]) else ""
    # The launcher may print a bare "java" (or no java at all): it starts $JAVA_HOME/bin/java,
    # else the java on PATH. Resolve it to a file, or the classes get compiled for the wrong Java.
    candidates = [printed] if printed and os.path.isabs(printed) else []
    if java_home:
        candidates += [os.path.join(java_home, "bin", "java"), os.path.join(java_home, "bin", "java.exe")]
    import shutil
    candidates.append(shutil.which(printed or "java") or "")
    return next((c for c in candidates if c and os.path.isfile(c)), "")


def prepare_java_file(config, env):
    """Mode ``file``: a single ``.java`` (compiled here, with the other .java files of its folder)
    or ``.class`` file. Returns the configuration to launch: classpath + main class."""
    import hashlib
    from dataclasses import replace
    from pathlib import Path
    from platformdirs import user_cache_dir
    if getattr(config, "mode", "") != "file":
        return config
    if not config.java_file:
        raise ValueError("Choose the .java or .class file to run.")
    src = Path(os.path.expanduser(config.java_file))
    if not src.is_absolute() and config.working_dir:
        src = Path(os.path.expanduser(config.working_dir)) / src
    if not src.is_file():
        raise ValueError(f"{src} does not exist.")
    extra = [e for e in (config.classpath or "").split(os.pathsep) if e.strip()]
    if src.suffix == ".class":
        main = class_name_of(src, env)
        depth = main.count(".")
        root = src.parent.parents[depth - 1] if depth else src.parent
        return replace(config, mode="classpath", main_class=main, classpath=os.pathsep.join([str(root), *extra]))
    if src.suffix != ".java":
        raise ValueError(f"{src.name}: choose a .java or .class file.")
    text = src.read_text(encoding="utf-8", errors="replace")
    package = (_PACKAGE.search(text) or [None, ""])[1]
    main = f"{package}.{src.stem}" if package else src.stem
    sources = sorted(src.parent.glob("*.java"))  # helper classes of the same package
    build = Path(user_cache_dir("tornadovm-perf-toolkit")) / "classes" / hashlib.sha1(
        str(src.resolve()).encode()).hexdigest()[:12]
    uses_tornado = any("uk.ac.manchester.tornado" in p.read_text(encoding="utf-8", errors="replace")
                       for p in sources)
    if uses_tornado and config.launcher == "plain":
        raise ValueError(f"{src.name} uses TornadoVM (it imports uk.ac.manchester.tornado.api). Java profiling "
                         "runs plain Java without TornadoVM: profile it in 2 · TornadoVM profiling, or choose "
                         "the plain-Java version of the code here.")
    compile_cp = list(extra)
    if config.launcher != "plain":
        api = sorted(Path(env.tornado.sdk).rglob("tornado-api*.jar"))[:1] if env is not None and env.tornado.sdk \
            else []
        if uses_tornado and not api:
            raise ValueError(f"{src.name} uses TornadoVM, but no TornadoVM SDK (with tornado-api*.jar) was found "
                             "to compile it: set the TornadoVM SDK in Settings.")
        compile_cp += [str(p) for p in api]
    javac = _jdk_tool(env, "javac")
    if not javac:
        raise ValueError("javac (part of the JDK) was not found: set the JDK in Settings.")
    # Compile for the Java that will run it: e.g. javac 27 (Settings) but the tornado launcher's JDK 25.
    compiler = java_major(javac)
    # The Java that will run the classes. Without the plain launcher it can be either TornadoVM's
    # (the tornado launcher) or the JDK's (java + TornadoVM's flags, used when a path has a space,
    # e.g. ~/Library/Application Support): compile for the older one, which both can load.
    runtimes = {java_major(runtime_java(config, env))}
    if config.launcher != "plain" and env is not None:
        runtimes.add(java_major(getattr(env.jdk, "java", "")))
    runtimes.discard(0)
    runtime = min(runtimes) if runtimes else 0
    release = ["--release", str(runtime)] if runtime and compiler and runtime < compiler else []
    if compiler and not runtime:
        # Unknown runtime: compiling for the newest Java would fail to load on an older one.
        release = ["--release", str(min(compiler, MIN_TORNADO_JAVA if config.launcher != "plain" else compiler))]
    stamp = build / ".compiled"
    # recompile when the sources, the classpath, the JDK (e.g. changed in Settings) or the target change
    key = "\n".join([os.pathsep.join(compile_cp), javac, str(compiler), str(runtime), " ".join(release)])
    newest = max(p.stat().st_mtime for p in sources)
    if not (stamp.is_file() and stamp.stat().st_mtime >= newest and stamp.read_text(encoding="utf-8") == key):
        build.mkdir(parents=True, exist_ok=True)
        cmd = [javac, *release, "-d", str(build), *(["-cp", os.pathsep.join(compile_cp)] if compile_cp else []),
               *map(str, sources)]
        res = run(cmd, timeout=600)
        if not res.ok and "preview features" in res.output and (runtime or compiler):
            # TornadoVM built for JDK 21 uses Java 21 preview features (the FFM API): compile
            # with them too; its launcher already runs with --enable-preview.
            cmd = [javac, "--enable-preview", "--release", str(runtime or compiler),
                   *[a for a in cmd[1:] if a not in release]]
            res = run(cmd, timeout=600)
        if not res.ok:
            errors = "\n".join(ln for ln in res.output.splitlines() if not ln.startswith("Picked up "))
            raise ValueError(f"Compiling {src.name} failed: {errors.strip()[-1200:]}")
        stamp.write_text(key, encoding="utf-8")
    return replace(config, mode="classpath", main_class=main, classpath=os.pathsep.join([str(build), *extra]))
