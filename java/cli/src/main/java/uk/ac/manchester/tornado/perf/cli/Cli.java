// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.cli;

import uk.ac.manchester.tornado.perf.core.PyJson;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import uk.ac.manchester.tornado.perf.core.Adapters;
import uk.ac.manchester.tornado.perf.core.Advisor;
import uk.ac.manchester.tornado.perf.core.Apps;
import uk.ac.manchester.tornado.perf.core.Attach;
import uk.ac.manchester.tornado.perf.core.Baselines;
import uk.ac.manchester.tornado.perf.core.Cleanup;
import uk.ac.manchester.tornado.perf.core.Comparison;
import uk.ac.manchester.tornado.perf.core.Environment;
import uk.ac.manchester.tornado.perf.core.Goals;
import uk.ac.manchester.tornado.perf.core.Json;
import uk.ac.manchester.tornado.perf.core.ToolOptions;
import uk.ac.manchester.tornado.perf.core.Probes;
import uk.ac.manchester.tornado.perf.core.Projects;
import uk.ac.manchester.tornado.perf.core.PyFormat;
import uk.ac.manchester.tornado.perf.core.Remote;
import uk.ac.manchester.tornado.perf.core.RunConfig;
import uk.ac.manchester.tornado.perf.core.Runner;
import uk.ac.manchester.tornado.perf.core.Session;
import uk.ac.manchester.tornado.perf.core.SessionStore;
import uk.ac.manchester.tornado.perf.core.Settings;
import uk.ac.manchester.tornado.perf.core.Shell;
import uk.ac.manchester.tornado.perf.core.Sweeps;
import uk.ac.manchester.tornado.perf.core.Target;
import uk.ac.manchester.tornado.perf.core.Trace;
import uk.ac.manchester.tornado.perf.core.HwCheck;
import uk.ac.manchester.tornado.perf.core.Validation;
import uk.ac.manchester.tornado.perf.cli.ArgParse.Exit;
import uk.ac.manchester.tornado.perf.cli.ArgParse.Help;
import uk.ac.manchester.tornado.perf.cli.ArgParse.Kind;
import uk.ac.manchester.tornado.perf.cli.ArgParse.Opt;
import uk.ac.manchester.tornado.perf.cli.ArgParse.Pos;
import uk.ac.manchester.tornado.perf.cli.ArgParse.Parser;
import uk.ac.manchester.tornado.perf.cli.ArgParse.UsageError;

import static uk.ac.manchester.tornado.perf.core.PyJson.pyJson;

/**
 * {@code tornado-perf}: command-line access to discovery, projects, runs, comparison, advice and validation. Its texts,
 * JSON documents ({@code --json}, the contract used by TornadoInsight and CI scripts, see docs/CLI_CONTRACT.md) and exit
 * codes are checked against frozen fixtures. This class defines the commands and their options, parses and dispatches;
 * beside it: {@link CliCommands} (one method per command), {@link ArgParse} (the argument parser) and {@link PyJson} (the
 * JSON format).
 */
public final class Cli {
    static final int CONTRACT_VERSION = 1;
    static final Map<String, String> STATE_ICON = Map.of("ready", "✔", "partial", "◐", "incompatible", "✖", "not_installed", "○");
    static final List<String> SOURCES = List.of("tornado-profiler", "tornado-bytecodes", "tornado-kernels", "jfr");

    final PrintStream out, err;
    final Map<String, Object> a;
    final boolean json;
    final Settings settings;
    final SessionStore sessions;
    final Projects projects;
    /** Reads the answer to "Delete ...? [y/N]"; null when there is no terminal. */
    static volatile BufferedReader console = System.console() != null
            ? new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)) : null;

    final CliCommands commands = new CliCommands(this);

    private Cli(Map<String, Object> args, Settings settings, PrintStream out, PrintStream err) {
        this.a = args;
        this.settings = settings;
        this.out = out;
        this.err = err;
        this.json = flag("json");
        this.sessions = new SessionStore(settings.sessionsPath());
        this.projects = new Projects(settings.projectsPath());
    }

    /** 30, 30d, 12h, 2w -> days. */
    static double days(String text) {
        Matcher m = Pattern.compile("\\s*(\\d+(?:\\.\\d+)?)\\s*([dhw]?)\\s*").matcher(text == null ? "" : text);
        if (!m.matches()) throw new IllegalArgumentException(PyFormat.repr(text) + ": use e.g. 30d, 12h or 2w");
        double n = Double.parseDouble(m.group(1));
        return switch (m.group(2)) { case "h" -> n / 24; case "w" -> n * 7; default -> n; };
    }

    static final Parser MAIN = new Parser("tornado-perf", null, "TornadoVM Performance Toolkit")
            .opt("--settings", Kind.VALUE, "str", null, null, false, null, "settings.json to use (default: per-user settings)")
            .value("--tornado-sdk", "TornadoVM SDK folder (overrides settings and TORNADO_SDK)")
            .flag("--json", "print a JSON document instead of text")
            .flag("--debug", "say on stderr what is detected and run, and errors passed over (also TORNADO_PERF_DEBUG=1)");

    static final Map<String, Parser> COMMANDS = new LinkedHashMap<>();

    static Parser sub(String name, String help) { return sub(name, help, null); }

    static Parser sub(String name, String help, String description) {
        Parser p = new Parser("tornado-perf " + name, help, description);
        COMMANDS.put(name, p);
        return p;
    }

    static Parser appArgs(Parser p) {
        return p.value("--project", "use the application setup of this project")
                .value("--goal", "what to find out (see `tornado-perf goals`); decides the tools")
                .append("--tool", "tool id (repeatable); overrides --goal")
                .append("--task", "graph.task to place on the target device (repeatable)")
                .append("--jvm", "extra JVM option (repeatable)")
                .opt("--repeat", Kind.VALUE, "int", null, null, false, null, "measured launches (median wall time)")
                .opt("--max-repeat", Kind.VALUE, "int", null, null, false, "N",
                        "keep launching, up to N measured launches, until the mean wall time is known within 1%")
                .opt("--warmup", Kind.VALUE, "int", null, null, false, null, "warm-up launches before measuring")
                .flag("--positional", "pass app arguments positionally, not --params")
                .flag("--combine", "run vendor tools in the same launch")
                .opt("--tool-option", Kind.APPEND, "str", null, null, false, "TOOL.KEY=VALUE",
                        "a profiling tool's option (repeatable), e.g. jfr.settings=profile")
                .opt("--launcher", Kind.VALUE, "str", null, List.of("tornado", "java", "plain"), false, null,
                        "tornado: the TornadoVM launcher (default); java: plain java + TornadoVM's JVM flags; plain: plain java without "
                                + "TornadoVM (Java profiling, target java)")
                .append("--baseline-arg", "extra app argument for the plain-Java run (repeatable), e.g. --baseline-arg=--sequential")
                .opt("--jmh", Kind.VALUE, "str", null, null, false, "JAR", "run JMH benchmarks from this JAR; JMH options after --")
                .pos("app", "...", null, "-- File.java|File.class ARGS | -cp CP MAIN ARGS | -jar JAR ARGS | -m MODULE ARGS");
    }

    static {
        sub("system", "show hardware, TornadoVM devices and tool availability");
        sub("project", "create, list or show projects")
                .pos("action", "1", List.of("create", "list", "show"), null)
                .pos("path", "?", null, "create: Maven/Gradle folder, JAR or classes folder; show: project id")
                .value("--name", null)
                .flag("--no-build-tool", "do not call Maven/Gradle to get the classpath");
        appArgs(sub("run", "run the application on one target")
                .opt("--target", Kind.VALUE, "str", null, null, true, null, "target key from `system`, e.g. ptx:0:0 or java"));
        appArgs(sub("compare", "run the application on several targets and compare")
                .opt("--target", Kind.APPEND, "str", null, null, true, null, null));
        appArgs(sub("sweep", "run over a list of input sizes or parameter values (and devices)")
                .opt("--target", Kind.APPEND, "str", null, null, true, null, null)
                .opt("--param", Kind.VALUE, "str", "size", null, false, null, "placeholder name in the app arguments ({size}), or a label")
                .opt("--values", Kind.VALUE, "str", null, null, true, null, "comma/space separated, or a range like 128..4096x2")
                .opt("--where", Kind.VALUE, "str", "arg", List.of("arg", "jvm", "setting"), false, null, null)
                .value("--template", "jvm: option with {value}; setting: warmup_runs or repetitions"));
        sub("app", "profile a known application (jitLLM, ...) with its recipe")
                .pos("action", "1", List.of("list", "record"), null)
                .pos("app", "?", null, "app id (see `tornado-perf app list`)")
                .opt("--depth", Kind.VALUE, "str", "overview", null, false, null, "overview | detailed | java (see the recipe)")
                .opt("--set", Kind.APPEND, "str", null, null, false, "KEY=VALUE", "a recipe setting, e.g. model=~/models/x.gguf")
                .value("--name", "session name (default: the app's name)");
        sub("trace", "run YOUR start command with TornadoVM's profiler injected, collect a session")
                .value("--name", "name of the trace (traces with the same name form a history)")
                .value("--command", "the start command as one string (or give it after --)")
                .flag("--shell", "run the command through the shell (pipes, &&)")
                .value("--cwd", "working directory")
                .value("--goal", "what to find out (see `tornado-perf goals`); decides the sources")
                .opt("--source", Kind.APPEND, "str", null, SOURCES, false, null, "what to record (overrides --goal; default: profiler + JFR)")
                .value("--ready-url", "ready when this URL answers")
                .value("--ready-port", "ready when this port accepts connections ([host:]port)")
                .value("--ready-log", "ready when this text/regex appears in the output")
                .value("--workload", "command to run once ready (through the shell)")
                .opt("--stop", Kind.VALUE, "str", "exit", List.of("exit", "after-workload", "after-time", "manual"), false, null, null)
                .opt("--duration", Kind.VALUE, "float", 60.0, null, false, null, "seconds after ready, for --stop after-time")
                .value("--group", "group traces under this id for history (default: from the name)")
                .pos("command_args", "...", null, "-- YOUR START COMMAND");
        sub("collect", "for apps started elsewhere: prepare settings, then collect the files")
                .pos("action", "1", List.of("prepare", "finish"), null)
                .pos("target", "?", null, "prepare: a name; finish: the session id")
                .value("--goal", "what to find out (see `tornado-perf goals`)")
                .opt("--source", Kind.APPEND, "str", null, SOURCES, false, null, null);
        sub("jvms", "list running JVMs (for attach), or print the start command of one")
                .opt("--command-of", Kind.VALUE, "int", null, null, false, "PID", "print a runnable start command for this JVM (to paste into trace)");
        sub("attach", "record a running JVM with JFR and/or async-profiler")
                .opt("--pid", Kind.VALUE, "int", null, null, true, null, null)
                .value("--goal", "quick or java (see `tornado-perf goals`)")
                .opt("--tool", Kind.APPEND, "str", null, Attach.TOOLS, false, null, null)
                .opt("--duration", Kind.VALUE, "float", 30.0, null, false, null, "seconds to record");
        sub("report", "write a self-contained HTML report of a session")
                .pos("session", "1", null, null)
                .opt("--html", Kind.VALUE, "str", null, null, true, null, null);
        appArgs(sub("gate", "CI: run, compare with a baseline, fail with exit code 2 on regression")
                .opt("--target", Kind.VALUE, "str", null, null, true, null, null)
                .value("--baseline", "baseline session id or exported session .zip")
                .opt("--threshold", Kind.VALUE, "float", 0.05, null, false, null, "allowed wall-time growth (fraction)")
                .value("--report", "write an HTML report here")
                .value("--save-baseline", "export this run as a .zip to use as the next baseline"));
        sub("remote", "run on a remote GPU server over SSH and copy the session here")
                .pos("host", "1", null, "ssh destination, e.g. me@gpu-server (uses your ssh config and keys)")
                .pos("action", "1", null, "run | compare | sweep | attach | validate | list | fetch")
                .pos("rest", "...", null, "arguments for the remote tornado-perf command");
        sub("baseline", "pin a session as the reference for its project/trace and device")
                .pos("action", "1", List.of("set", "clear", "show"), null)
                .pos("session", "1", null, null);
        sub("goals", "list the goals (what to find out) and where they apply");
        sub("rerun", "run a session again with the same setup and compare with it")
                .pos("session", "1", null, null)
                .flag("--trust", "re-run a session recorded elsewhere (imported zip, fetched from a server); without it its command is "
                        + "shown and nothing runs");
        sub("advise", "optimization findings for a session").pos("session", "1", null, null);
        sub("diff", "before/after comparison of two runs")
                .pos("before", "1", null, null)
                .pos("after", "1", null, "session id, or 'latest' for the newest run of the same project and device")
                .opt("--fail-above", Kind.VALUE, "float", null, null, false, null,
                        "exit with code 2 if wall time grows by more than this fraction (e.g. 0.05), for CI regression checks");
        sub("import", "import a profiler output file into a new session")
                .pos("file", "1", null, null)
                .value("--tool", "tool that produced the file (auto-detected when omitted)");
        sub("sessions", "list sessions, or delete them (sessions delete ...)",
                "tornado-perf sessions [--project ID]  |  tornado-perf sessions delete [ID ...] [--failed] [--older-than 30d] [--dry-run] [--yes]")
                .pos("action", "?", List.of("list", "delete"), null)
                .pos("ids:ID", "*", null, "delete: these sessions (a comparison or sweep with its runs)")
                .value("--project", null)
                .flag("--failed", "delete: failed and cancelled sessions")
                .opt("--older-than", Kind.VALUE, "days", null, null, false, "AGE", "delete: sessions older than AGE (30d, 12h, 2w)")
                .flag("--dry-run", "delete: show what would go, delete nothing")
                .flag("--yes,-y", "delete: do not ask");
        appArgs(sub("validate", "Phase 0: check every tool/target combination on this machine")
                .opt("--out", Kind.VALUE, "str", "validation", null, false, null, "folder for the report")
                .flag("--include-unsupported", "also try combinations the matrix rejects"));
        appArgs(sub("hwcheck", "hardware check for a release: run the real tools on this machine and write a report")
                .opt("--out", Kind.VALUE, "str", "hwcheck", null, false, null, "folder for the report")
                .opt("--check", Kind.APPEND, "str", null, List.copyOf(HwCheck.CHECKS.keySet()), false, null,
                        "run only this check (repeatable); default: all")
                .opt("--expect", Kind.APPEND, "str", null, null, false, "BACKEND",
                        "a backend this machine must have (repeatable), e.g. --expect cuda --expect hip")
                .flag("--include-unsupported", "matrix check: also try combinations the matrix rejects"));
        agentPolicyArgs(sub("mcp", "agent API: Model Context Protocol server on stdin/stdout (for AI agents)"));
        agentPolicyArgs(sub("agent", "agent API from the command line: list the tools, or call one")
                .pos("action", "1", List.of("tools", "call"), null)
                .pos("tool", "?", null, "call: the tool name")
                .pos("arguments", "?", null, "call: the arguments as one JSON object")
                .flag("--full", "do not trim long results"));
    }

    static Parser agentPolicyArgs(Parser p) {
        return p.value("--policy", "agent policy file (.toml or .json; see docs/AGENT_API.md)")
                .opt("--allow-root", Kind.APPEND, "str", null, null, false, "DIR",
                        "allow programs given by path under this folder (repeatable); default: the current folder")
                .flag("--projects-only", "run only registered projects and sessions recorded here, no programs given by path")
                .opt("--allow-host", Kind.APPEND, "str", null, null, false, "HOST",
                        "let the agent run on this ssh destination (repeatable; see `tornado-perf remote`)")
                .opt("--max-run-seconds", Kind.VALUE, "float", null, null, false, null, "time limit per launch of the program");
    }

    static String mainUsage() {
        String choices = "{" + String.join(",", COMMANDS.keySet()) + "}";
        List<String> parts = new ArrayList<>(List.of("tornado-perf", "[-h]"));
        for (Opt o : MAIN.opts) parts.add("[" + o.names().get(0) + (o.kind() == Kind.FLAG ? "" : " " + Parser.metavar(o)) + "]");
        String indent = " ".repeat("usage: tornado-perf ".length());
        String single = "usage: " + String.join(" ", parts) + " " + choices + " ...";
        if (single.length() <= Parser.width()) return single;
        return "usage: " + String.join("\n", Parser.wrap(parts, indent, "usage: ", Parser.width())) + "\n"
                + String.join("\n", Parser.wrap(List.of(choices + " ..."), indent, null, Parser.width()));
    }

    static String mainHelp() {
        String choices = "{" + String.join(",", COMMANDS.keySet()) + "}";
        StringBuilder sb = new StringBuilder(mainUsage());
        sb.append("\n\nTornadoVM Performance Toolkit\n\npositional arguments:\n");
        List<String[]> pe = new ArrayList<>(), oe = new ArrayList<>();
        pe.add(new String[]{"  " + choices, null});
        COMMANDS.forEach((n, p) -> pe.add(new String[]{"    " + n, p.help}));
        oe.add(new String[]{"  -h, --help", "show this help message and exit"});
        for (Opt o : MAIN.opts) oe.add(new String[]{"  " + String.join(", ", o.names()) + (o.kind() == Kind.FLAG ? "" : " " + Parser.metavar(o)), o.help()});
        int column = Parser.column(pe, oe);
        for (String[] e : pe) sb.append(Parser.line(e[0], e[1], column));
        sb.append("\noptions:\n");
        for (String[] e : oe) sb.append(Parser.line(e[0], e[1], column));
        return sb.toString();
    }

    /**
     * For the app's launcher: a command (after tornado-perf's own options), -h or --json is the command line.
     * --settings and --tornado-sdk alone are not: the window takes --settings too.
     */
    public static boolean isCommandLine(String[] args) {
        if (commandIndex(args) >= 0) return true;
        if (args.length == 0) return false;
        if (args[0].equals("-h") || args[0].equals("--help")) return true;
        for (int i = 0; i < args.length; i++) {
            String t = args[i];
            if (t.equals("--json")) return true;
            if (t.equals("--debug")) continue;
            if (t.equals("--settings") || t.equals("--tornado-sdk")) i++;
            else if (!t.startsWith("--settings=") && !t.startsWith("--tornado-sdk=")) return false;
        }
        return false;
    }

    /** The index of the command name after the global options, or -1 (no command: the desktop app starts). */
    public static int commandIndex(String[] args) {
        int i = 0;
        while (i < args.length) {
            String t = args[i];
            if (t.equals("--settings") || t.equals("--tornado-sdk")) i += 2;
            else if (t.startsWith("--settings=") || t.startsWith("--tornado-sdk=") || t.equals("--json") || t.equals("--debug")) i++;
            else return COMMANDS.containsKey(t) ? i : -1;
        }
        return -1;
    }

    public static void main(String[] args) {
        PrintStream out = stdout(System.out), err = stdout(System.err);
        // Ctrl-C, SIGTERM, SIGHUP: cancel the running sessions, which stops the programs they started (they would
        // otherwise keep running) and saves them as cancelled; then report "interrupted" with exit code 1.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (!Runner.anyRunning() || "mcp".equals(currentCommand)) {
                if ("mcp".equals(currentCommand)) Runner.cancelAll(15_000);
                return;
            }
            int stopped = Runner.cancelAll(15_000);
            String msg = "Interrupted" + (stopped > 0 ? ": stopped " + stopped + " running session(s) and their programs." : ".");
            if (currentJson) {
                ObjectNode o = Json.object();
                o.put("contract", CONTRACT_VERSION).put("error", msg).put("error_code", "interrupted");
                out.println(pyJson(o, -1));
            } else {
                err.println("error: " + msg);
            }
            out.flush();
            err.flush();
            Runtime.getRuntime().halt(1);
        }, "interrupted"));
        System.exit(run(args, out, err));
    }

    /** The command and --json of this process, for the interrupt hook. */
    static volatile String currentCommand = "";
    static volatile boolean currentJson;

    /**
     * Without a locale (the C/POSIX locale: containers, ssh, CI) Java writes "?" for every character outside ASCII;
     * Python then writes UTF-8, and so does this. A terminal with its own encoding (e.g. a Windows code page) keeps it.
     */
    static PrintStream stdout(PrintStream stream) {
        java.nio.charset.Charset cs = stream.charset();
        return cs.equals(StandardCharsets.US_ASCII) ? new PrintStream(new java.io.FileOutputStream(
                stream == System.err ? java.io.FileDescriptor.err : java.io.FileDescriptor.out), true, StandardCharsets.UTF_8) : stream;
    }

    public static int run(String[] argv, PrintStream out, PrintStream err) {
        Map<String, Object> args = new LinkedHashMap<>();
        Parser parser = MAIN;
        try {
            // global options, then the command and its own options
            List<String> list = List.of(argv);
            int i = 0;
            for (Opt o : MAIN.opts) args.put(o.dest(), o.dflt());
            while (i < list.size() && !COMMANDS.containsKey(list.get(i))) {
                String t = list.get(i);
                if (t.equals("-h") || t.equals("--help")) {
                    out.print(mainHelp());
                    return 0;
                }
                if (t.equals("--json")) {
                    args.put("json", true);
                    i++;
                } else if (t.equals("--debug")) {
                    args.put("debug", true);
                    uk.ac.manchester.tornado.perf.core.Log.enable(true);
                    i++;
                } else if (t.startsWith("--settings") || t.startsWith("--tornado-sdk")) {
                    String name = t.contains("=") ? t.substring(0, t.indexOf('=')) : t;
                    Opt o = MAIN.find(name);
                    if (o == null) throw new UsageError("tornado-perf", "unrecognized arguments: " + t);
                    String v;
                    if (t.contains("=")) {
                        v = t.substring(t.indexOf('=') + 1);
                        i++;
                    } else {
                        if (i + 1 >= list.size() || Parser.optionLike(list.get(i + 1))) throw new UsageError("tornado-perf", "argument " + name + ": expected one argument");
                        v = list.get(i + 1);
                        i += 2;
                    }
                    args.put(o.dest(), v);
                } else if (Parser.optionLike(t)) {
                    throw new UsageError("tornado-perf", "unrecognized arguments: " + t);
                } else {
                    throw new UsageError("tornado-perf", "argument command: invalid choice: " + PyFormat.repr(t) + " (choose from "
                            + String.join(", ", COMMANDS.keySet().stream().map(PyFormat::repr).toList()) + ")");
                }
            }
            if (i >= list.size()) throw new UsageError("tornado-perf", "the following arguments are required: command");
            String command = list.get(i);
            args.put("_command", command);
            parser = COMMANDS.get(command);
            parser.parse(list.subList(i + 1, list.size()), args);
        } catch (Help h) {
            out.print(parser == MAIN ? mainHelp() : parser.helpText());
            return 0;
        } catch (UsageError e) {
            Parser p = e.prog.equals("tornado-perf") ? null : COMMANDS.get(e.prog.substring("tornado-perf ".length()));
            err.println(p != null ? p.usage() : mainUsage());
            err.println(e.prog + ": error: " + e.getMessage());
            return 2;
        }
        Settings settings = Settings.load(args.get("settings") == null ? null : Path.of((String) args.get("settings")));
        if (args.get("tornado_sdk") != null && !((String) args.get("tornado_sdk")).isEmpty()) settings.tornadoSdk = (String) args.get("tornado_sdk");
        Adapters.init();
        Cli ctx = new Cli(args, settings, out, err);
        currentCommand = (String) args.get("_command");
        currentJson = ctx.json;
        try {
            return ctx.dispatch((String) args.get("_command"));
        } catch (UsageError e) {
            err.println(COMMANDS.get(e.prog.substring("tornado-perf ".length())).usage());
            err.println(e.prog + ": error: " + e.getMessage());
            return 2;
        } catch (RuntimeException | IOException e) {  // --json: always one error document, also for a bug in the toolkit
            String[] described = described(e);
            if (described[1].equals("internal")) e.printStackTrace(err);
            if (ctx.json) {
                ObjectNode o = Json.object();
                o.put("contract", CONTRACT_VERSION).put("error", described[0]).put("error_code", described[1]);
                out.println(pyJson(o, -1));
            } else {
                err.println("error: " + described[0]);
            }
            return 1;
        }
    }

    /** {message, error_code} of an error, in words rather than errno texts (as Python's _described). */
    static String[] described(Exception e) {
        Throwable t = e instanceof UncheckedIOException u && u.getCause() != null ? u.getCause() : e;
        if (t instanceof Exit x) return new String[]{x.getMessage(), x.code};
        if (t instanceof Runner.UntrustedRerun) return new String[]{t.getMessage(), "untrusted-session"};
        if (t instanceof NoSuchFileException n && n.getFile() != null) {
            Path path = Path.of(n.getFile());
            String name = path.getFileName().toString();
            Path parent = path.getParent();
            if (name.equals("session.json") && parent != null) {
                return new String[]{"No session " + PyFormat.repr(parent.getFileName().toString()) + "; see `tornado-perf sessions`.",
                        "unknown-session"};
            }
            if (name.endsWith(".json") && parent != null && parent.getFileName().toString().equals("projects")) {
                return new String[]{"No project " + PyFormat.repr(name.substring(0, name.length() - 5)) + "; see `tornado-perf project list`.",
                        "unknown-project"};
            }
            return new String[]{"File not found: " + n.getFile(), "file-not-found"};
        }
        if (!(t instanceof IllegalArgumentException || t instanceof IOException)) {
            return new String[]{"Internal error (a bug in the toolkit, please report it): " + t, "internal"};
        }
        String text = String.valueOf(t.getMessage());
        if (text.startsWith("Unknown goal")) return new String[]{text, "unknown-goal"};
        if (text.contains("needs `tornado-perf")) return new String[]{text, "goal-needs-command"};
        return new String[]{text, "error"};
    }

    /** As Python's str() of ValueError / FileNotFoundError. */
    static String message(Exception e) {
        return described(e)[0];
    }

    int dispatch(String command) throws IOException {
        return switch (command) {
            case "system" -> commands.system();
            case "project" -> commands.project();
            case "run" -> commands.runCmd();
            case "compare" -> commands.compareCmd();
            case "sweep" -> commands.sweep();
            case "app" -> commands.app();
            case "trace" -> commands.trace();
            case "collect" -> commands.collect();
            case "jvms" -> commands.jvms();
            case "attach" -> commands.attach();
            case "report" -> commands.report();
            case "gate" -> commands.gate();
            case "remote" -> commands.remote();
            case "baseline" -> commands.baseline();
            case "goals" -> commands.goals();
            case "rerun" -> commands.rerun();
            case "advise" -> commands.advise();
            case "diff" -> commands.diffCmd();
            case "import" -> commands.importCmd();
            case "sessions" -> commands.sessionsCmd();
            case "validate" -> commands.validate();
            case "hwcheck" -> commands.hwcheck();
            case "mcp" -> AgentCli.mcp(this);
            case "agent" -> AgentCli.agent(this);
            default -> throw new IllegalStateException(command);
        };
    }

    // -- helpers -------------------------------------------------------------------------------------

    boolean flag(String k) { return Boolean.TRUE.equals(a.get(k)); }

    String str(String k) { return (String) a.get(k); }

    /** Python truthiness of a string option. */
    boolean given(String k) {
        Object v = a.get(k);
        return v != null && !(v instanceof String s && s.isEmpty()) && !(v instanceof List<?> l && l.isEmpty());
    }

    @SuppressWarnings("unchecked")
    List<String> strs(String k) { return a.get(k) == null ? null : (List<String>) a.get(k); }

    void print(String s) { out.println(s); }

    /** Ctx.out: one JSON document with the contract version, or the text (when there is any). */
    void emit(ObjectNode data, String text) {
        if (json) {
            ObjectNode o = Json.object();
            o.put("contract", CONTRACT_VERSION);
            o.setAll(data);
            out.println(pyJson(o, 2));
        } else if (text != null && !text.isEmpty()) {
            out.println(text);
        }
    }

    static String ljust(Object s, int n) { return String.format("%-" + n + "s", s); }

    static String rjust(Object s, int n) { return String.format("%" + n + "s", s); }

    static String label(Session s) {
        JsonNode t = s.target();
        return t != null && t.has("label") ? t.get("label").asText() : "?";
    }

    Environment discover() { return Environment.discover(settings); }

    RunConfig appConfig(String name) throws IOException {
        RunConfig cfg;
        if (given("jmh")) {
            List<String> rest = new ArrayList<>(strs("app"));
            if (!rest.isEmpty() && rest.get(0).equals("--")) rest.remove(0);
            cfg = new RunConfig();
            cfg.name = name;
            cfg.mode = "jmh";
            cfg.jar = str("jmh");
            cfg.jmhArgs = rest;
        } else if (given("project")) {
            ObjectNode p = projects.get(str("project"));
            cfg = RunConfig.fromJson(p.path("config"));
            cfg.project = Json.text(p, "id");
            if (cfg.name.isEmpty() || cfg.name.equals("run")) cfg.name = Json.text(p, "name");
        } else {
            List<String> rest = new ArrayList<>(strs("app"));
            if (!rest.isEmpty() && rest.get(0).equals("--")) rest.remove(0);
            cfg = new RunConfig();
            cfg.name = name;
            cfg.argsStyle = flag("positional") ? "positional" : "params";
            String first = rest.isEmpty() ? "" : rest.get(0);
            if (first.equals("-jar") && rest.size() > 1) {
                cfg.mode = "jar";
                cfg.jar = rest.get(1);
                cfg.appArgs = new ArrayList<>(rest.subList(2, rest.size()));
            } else if (first.equals("-m") && rest.size() > 1) {
                cfg.mode = "module";
                cfg.module = rest.get(1);
                cfg.appArgs = new ArrayList<>(rest.subList(2, rest.size()));
            } else if (!rest.isEmpty() && (first.endsWith(".java") || first.endsWith(".class"))) {
                cfg.mode = "file";
                cfg.javaFile = first;
                cfg.appArgs = new ArrayList<>(rest.subList(1, rest.size()));
            } else if ((first.equals("-cp") || first.equals("-classpath")) && rest.size() > 2) {
                cfg.classpath = rest.get(1);
                cfg.mainClass = rest.get(2);
                cfg.appArgs = new ArrayList<>(rest.subList(3, rest.size()));
            } else if (!rest.isEmpty()) {
                cfg.mainClass = first;
                cfg.appArgs = new ArrayList<>(rest.subList(1, rest.size()));
            } else {
                throw new Exit("Give the application after `--` (e.g. -- -cp app.jar demo.Main 1024) or --project ID", "app-missing");
            }
        }
        if (given("task")) cfg.deviceTasks = new ArrayList<>(strs("task"));
        if (given("jvm")) cfg.jvmOptions.addAll(strs("jvm"));
        if (flag("combine")) cfg.combinePasses = true;
        if (given("tool_option")) {
            ObjectNode options = cfg.toolOptions == null ? Json.object() : cfg.toolOptions.deepCopy();
            for (String text : strs("tool_option")) {
                String[] o = ToolOptions.parse(text);
                (options.has(o[0]) ? (ObjectNode) options.get(o[0]) : options.putObject(o[0])).put(o[1], o[2]);
            }
            cfg.toolOptions = ToolOptions.check(options);
        }
        if (a.get("repeat") != null && (Integer) a.get("repeat") != 0) cfg.repetitions = (Integer) a.get("repeat");
        if (a.get("max_repeat") != null && (Integer) a.get("max_repeat") != 0) cfg.maxRepetitions = (Integer) a.get("max_repeat");
        if (a.get("warmup") != null) cfg.warmupRuns = (Integer) a.get("warmup");
        if (given("launcher")) cfg.launcher = str("launcher");
        if (given("baseline_arg")) cfg.baselineArgs = new ArrayList<>(strs("baseline_arg"));
        return cfg;
    }

    /** --tool wins; otherwise the --goal decides; otherwise the TornadoVM profiler (JFR when every target is plain Java). */
    List<String> tools(String kind, Environment env, List<Target> targets, String mode) {
        if (given("tool")) return strs("tool");
        String goalId = str("goal");
        if (goalId == null || goalId.isEmpty()) {
            boolean plainJava = !targets.isEmpty() && targets.stream().allMatch(t -> t.backend.equals("java"));
            return kind.equals("code") && !plainJava ? List.of("tornado-profiler") : List.of("jfr");
        }
        Goals.Goal goal = Goals.get(goalId);
        if (kind.equals("code") && !goal.mode().equals(mode) && !(mode.equals("sweep") && goal.mode().equals("run"))) { // a sweep runs it per value
            throw new IllegalArgumentException("The goal '" + goal.name() + "' needs `tornado-perf " + goal.mode() + "`.");
        }
        List<String> tools = Goals.tools(goalId, kind, env, targets, null);
        if (tools.isEmpty()) throw new IllegalArgumentException("None of the data sources of '" + goal.name() + "' are available here.");
        return tools;
    }

    static Target target(Environment env, String key) {
        Target t = env.target(key);
        if (t == null) throw new Exit("Unknown target " + PyFormat.repr(key) + "; run `tornado-perf system` to list targets.", "unknown-target");
        return t;
    }

    void learn(List<String> ids) throws IOException {
        for (String id : ids) {
            Session s = sessions.get(id);
            if (!s.project().isEmpty()) {
                try {
                    projects.get(s.project());
                    projects.learnTasks(s.project(), s);
                } catch (IOException | IllegalArgumentException ignored) {
                    uk.ac.manchester.tornado.perf.core.Log.swallowed(ignored);
                    // traces group by name, not by a saved project
                }
            }
        }
    }

    List<Session> children(Session s) throws IOException {
        List<Session> out = new ArrayList<>();
        for (String c : s.children()) out.add(sessions.get(c));
        return out;
    }

    ObjectNode sessionResult(Session session) throws IOException {
        ObjectNode data = Json.object();
        data.set("session", session.json());
        data.put("folder", sessions.path(session.id()).toString());
        data.set("advice", Advisor.adviseSession(sessions, session.id(), null));
        if (session.kind().equals("comparison")) {
            data.set("comparison", Comparison.compare(children(session)));
        } else if (session.kind().equals("sweep")) {
            data.set("sweep", Sweeps.result(session, children(session)));
        } else {
            Object[] ref = Baselines.referenceFor(sessions, session);
            if (ref[0] != null) {
                ObjectNode d = Comparison.diff((Session) ref[0], session);
                d.put("against", (String) ref[1]);
                data.set("diff", d);
            }
            data.put("is_baseline", Baselines.isBaseline(sessions, session));
        }
        return data;
    }

    void printFindings(JsonNode advice) {
        for (JsonNode run : advice.path("runs")) {
            for (JsonNode f : run.path("findings")) {
                if (f.path("severity").asText().equals("info")) continue;
                double share = f.path("impact_share").asDouble(0);
                String impact = share != 0 ? " (" + PyFormat.pct0(share) + " of time)" : "";
                print("[" + f.path("severity").asText() + "] " + run.path("target").asText() + ": " + f.path("title").asText() + impact
                        + "\n         → " + f.path("fix").asText());
            }
        }
    }

    /** status: session id, the message on its own line, and the findings (text mode). */
    int sessionOutcome(Session session, ObjectNode data, String head) {
        emit(data, head + (session.message().isEmpty() ? "" : "\n  " + session.message()));
        if (!json) printFindings(data.get("advice"));
        return session.status().equals(Session.COMPLETED) ? 0 : 1;
    }

}
