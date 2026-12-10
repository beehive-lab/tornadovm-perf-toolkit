// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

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
import uk.ac.manchester.tornado.perf.core.Validation;

/**
 * {@code tornado-perf}: command-line access to discovery, projects, runs, comparison, advice and validation.
 * Port of cli.py: the same commands, options, texts, JSON documents ({@code --json}, the contract used by
 * TornadoInsight and CI scripts, see docs/CLI_CONTRACT.md) and exit codes.
 */
public final class Cli {
    static final int CONTRACT_VERSION = 1;
    static final Map<String, String> STATE_ICON = Map.of("ready", "✔", "partial", "◐", "incompatible", "✖", "not_installed", "○");
    static final List<String> SOURCES = List.of("tornado-profiler", "tornado-bytecodes", "tornado-kernels", "jfr");

    final PrintStream out, err;
    final Map<String, Object> a;
    final boolean json;
    final Settings settings;
    private final SessionStore sessions;
    private final Projects projects;
    /** Reads the answer to "Delete ...? [y/N]"; null when there is no terminal. */
    static volatile BufferedReader console = System.console() != null
            ? new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)) : null;

    private Cli(Map<String, Object> args, Settings settings, PrintStream out, PrintStream err) {
        this.a = args;
        this.settings = settings;
        this.out = out;
        this.err = err;
        this.json = flag("json");
        this.sessions = new SessionStore(settings.sessionsPath());
        this.projects = new Projects(settings.projectsPath());
    }

    // -- the argument parser (argparse's rules for what this command line uses) ----------------------

    /** argparse's errors: usage and message on stderr, exit code 2. */
    static final class UsageError extends RuntimeException {
        final String prog;

        UsageError(String prog, String message) {
            super(message);
            this.prog = prog;
        }
    }

    /** An error for the user with a stable code for --json ("error_code"), as Python's CliError. */
    static final class Exit extends IllegalArgumentException {
        final String code;

        Exit(String message, String code) {
            super(message);
            this.code = code;
        }
    }

    /** -h: the help was printed. */
    static final class Help extends RuntimeException {
        Help() { super(null, null, false, false); }
    }

    enum Kind { FLAG, VALUE, APPEND }

    record Opt(List<String> names, String dest, Kind kind, String type, Object dflt, List<String> choices, boolean required,
               String metavar, String help) {}

    /** nargs: "1", "?", "*" or "..." (argparse.REMAINDER). */
    record Pos(String dest, String nargs, List<String> choices, String help, String metavar) {}

    static final class Parser {
        final String prog, help, description;
        final List<Opt> opts = new ArrayList<>();
        final List<Pos> pos = new ArrayList<>();

        Parser(String prog, String help, String description) {
            this.prog = prog;
            this.help = help;
            this.description = description;
        }

        Parser opt(String names, Kind kind, String type, Object dflt, List<String> choices, boolean required, String metavar, String help) {
            List<String> n = List.of(names.split(","));
            String longest = n.stream().filter(x -> x.startsWith("--")).findFirst().orElse(n.get(0));
            opts.add(new Opt(n, longest.replaceFirst("^-+", "").replace('-', '_'), kind, type, dflt, choices, required, metavar, help));
            return this;
        }

        Parser flag(String names, String help) { return opt(names, Kind.FLAG, "str", false, null, false, null, help); }

        Parser value(String names, String help) { return opt(names, Kind.VALUE, "str", null, null, false, null, help); }

        Parser append(String names, String help) { return opt(names, Kind.APPEND, "str", null, null, false, null, help); }

        Parser pos(String dest, String nargs, List<String> choices, String help) {
            String[] dm = dest.split(":");  // "ids:ID": the value's name in usage and help
            pos.add(new Pos(dm[0], nargs, choices, help, dm.length > 1 ? dm[1] : dm[0]));
            return this;
        }

        Opt find(String name) {
            for (Opt o : opts) if (o.names.contains(name)) return o;
            return null;
        }

        static boolean optionLike(String s) {
            return s.startsWith("-") && s.length() > 1 && !s.matches("-\\d+(\\.\\d*)?|-\\.\\d+");
        }

        Object convert(Opt o, String v) {
            String label = String.join("/", o.names);
            if (o.choices != null && !o.choices.contains(v)) {
                throw new UsageError(prog, "argument " + label + ": invalid choice: " + PyFormat.repr(v) + " (choose from "
                        + String.join(", ", o.choices.stream().map(PyFormat::repr).toList()) + ")");
            }
            try {
                return switch (o.type) {
                    case "int" -> Integer.valueOf(v.strip().replace("_", ""));
                    case "float" -> Double.valueOf(pyFloat(v));
                    case "days" -> days(v);
                    default -> v;
                };
            } catch (NumberFormatException e) {
                throw new UsageError(prog, "argument " + label + ": invalid " + o.type + " value: " + PyFormat.repr(v));
            } catch (IllegalArgumentException e) {
                throw new UsageError(prog, "argument " + label + ": " + e.getMessage());
            }
        }

        static String pyFloat(String v) {
            String s = v.strip().toLowerCase(Locale.ROOT);
            if (s.matches("[+-]?(inf|infinity|nan)")) return s.replace("infinity", "Infinity").replace("inf", "Infinity").replace("nan", "NaN");
            if (!s.matches("[+-]?(\\d[\\d_]*(\\.[\\d_]*)?|\\.\\d[\\d_]*)(e[+-]?\\d+)?")) throw new NumberFormatException(v);
            return s.replace("_", "");
        }

        Map<String, Object> parse(List<String> argv, Map<String, Object> into) {
            for (Opt o : opts) into.put(o.dest, o.dflt);
            for (Pos p : pos) into.put(p.dest, p.nargs.equals("*") || p.nargs.equals("...") ? new ArrayList<String>() : null);
            List<String> positionals = new ArrayList<>();
            List<String> unknown = new ArrayList<>();
            List<String> seen = new ArrayList<>();
            boolean remainder = pos.stream().anyMatch(p -> p.nargs.equals("..."));
            int i = 0;
            while (i < argv.size()) {
                String t = argv.get(i);
                if (t.equals("--")) {
                    if (remainder && remainderStarts(positionals.size())) {
                        positionals.addAll(argv.subList(i, argv.size()));
                        break;
                    }
                    positionals.addAll(argv.subList(i + 1, argv.size()));
                    break;
                }
                if (!optionLike(t)) {
                    // argparse matches the positionals greedily: once the ones before the remainder can be filled
                    // from the plain words here, the remainder takes everything after them, options included
                    int need = before() - positionals.size(), words = 0;
                    while (i + words < argv.size() && !optionLike(argv.get(i + words)) && !argv.get(i + words).equals("--")) words++;
                    if (remainder && words >= need) {
                        positionals.addAll(argv.subList(i, argv.size()));
                        break;
                    }
                    positionals.add(t);
                    i++;
                    continue;
                }
                if (t.equals("-h") || t.equals("--help")) {
                    throw new Help();
                }
                String name = t, inline = null;
                int eq = t.indexOf('=');
                if (t.startsWith("--") && eq > 0) {
                    name = t.substring(0, eq);
                    inline = t.substring(eq + 1);
                }
                Opt o = find(name);
                final String prefix = name;
                if (o == null && t.startsWith("--")) {  // argparse accepts unique prefixes of long options
                    List<Opt> matches = new ArrayList<>();
                    for (Opt x : opts) for (String n : x.names) if (n.startsWith("--") && n.startsWith(prefix) && !matches.contains(x)) matches.add(x);
                    if (matches.size() > 1) {
                        throw new UsageError(prog, "ambiguous option: " + prefix + " could match "
                                + String.join(", ", matches.stream().map(m -> m.names.stream().filter(n -> n.startsWith(prefix)).findFirst().orElse("")).toList()));
                    }
                    if (matches.size() == 1) o = matches.get(0);
                }
                if (o == null) {
                    unknown.add(t);
                    i++;
                    continue;
                }
                seen.add(o.dest);
                String label = String.join("/", o.names);
                if (o.kind == Kind.FLAG) {
                    if (inline != null) throw new UsageError(prog, "argument " + label + ": ignored explicit argument " + PyFormat.repr(inline));
                    into.put(o.dest, true);
                    i++;
                    continue;
                }
                String v;
                if (inline != null) {
                    v = inline;
                    i++;
                } else {
                    if (i + 1 >= argv.size() || optionLike(argv.get(i + 1)) || argv.get(i + 1).equals("--")) {
                        throw new UsageError(prog, "argument " + label + ": expected one argument");
                    }
                    v = argv.get(i + 1);
                    i += 2;
                }
                Object value = convert(o, v);
                if (o.kind == Kind.APPEND) {
                    @SuppressWarnings("unchecked")
                    List<Object> list = (List<Object>) into.get(o.dest);
                    if (list == null) {
                        list = new ArrayList<>();
                        into.put(o.dest, list);
                    }
                    list.add(value);
                } else {
                    into.put(o.dest, value);
                }
            }
            // positionals in order
            int k = 0;
            List<String> missing = new ArrayList<>();
            for (Pos p : pos) {
                switch (p.nargs) {
                    case "1" -> {
                        if (k < positionals.size()) into.put(p.dest, check(p, positionals.get(k++)));
                        else missing.add(p.dest);
                    }
                    case "?" -> {
                        if (k < positionals.size()) into.put(p.dest, check(p, positionals.get(k++)));
                    }
                    default -> {
                        List<String> rest = new ArrayList<>(positionals.subList(k, positionals.size()));
                        k = positionals.size();
                        if (p.nargs.equals("*")) for (String r : rest) check(p, r);
                        into.put(p.dest, rest);
                    }
                }
            }
            for (Opt o : opts) if (o.required && !seen.contains(o.dest)) missing.add(String.join("/", o.names));
            if (!missing.isEmpty()) throw new UsageError(prog, "the following arguments are required: " + String.join(", ", missing));
            if (k < positionals.size()) unknown.addAll(positionals.subList(k, positionals.size()));
            if (!unknown.isEmpty()) throw new UsageError("tornado-perf", "unrecognized arguments: " + String.join(" ", unknown));
            return into;
        }

        /** The remainder starts once every positional before it has a value. */
        private boolean remainderStarts(int given) { return given >= before(); }

        /** The number of required positionals before the remainder. */
        private int before() {
            int n = 0;
            for (Pos p : pos) {
                if (p.nargs.equals("...")) return n;
                if (p.nargs.equals("1")) n++;
            }
            return n;
        }

        private String check(Pos p, String v) {
            if (p.choices != null && !p.choices.contains(v)) {
                throw new UsageError(prog, "argument " + p.dest + ": invalid choice: " + PyFormat.repr(v) + " (choose from "
                        + String.join(", ", p.choices.stream().map(PyFormat::repr).toList()) + ")");
            }
            return v;
        }

        /** argparse's usage line, wrapped as it wraps it (options, then positionals, at COLUMNS - 2). */
        String usage() {
            List<String> optParts = new ArrayList<>(List.of("[-h]"));
            for (Opt o : opts) {
                String n = o.names.get(0);
                String m = o.kind == Kind.FLAG ? "" : " " + metavar(o);
                optParts.add(o.required ? n + m : "[" + n + m + "]");
            }
            List<String> posParts = new ArrayList<>();
            for (Pos p : pos) {
                String n = p.choices != null ? "{" + String.join(",", p.choices) + "}" : p.metavar();
                posParts.add(switch (p.nargs) {
                    case "?" -> "[" + n + "]";
                    case "*" -> "[" + n + " ...]";
                    case "..." -> "...";
                    default -> n;
                });
            }
            String prefix = "usage: ";
            List<String> all = new ArrayList<>(optParts);
            all.addAll(posParts);
            String single = prefix + prog + " " + String.join(" ", all);
            int width = width();
            if (single.length() <= width) return single;
            String indent = " ".repeat(prefix.length() + prog.length() + 1);
            List<String> lines = new ArrayList<>();
            List<String> first = new ArrayList<>(List.of(prog));
            first.addAll(optParts);
            lines.addAll(wrap(first, indent, prefix, width));
            lines.addAll(wrap(posParts, indent, null, width));
            return prefix + String.join("\n", lines);
        }

        /** Columns for help and usage (tests fix it; otherwise COLUMNS or 80, as argparse). */
        static volatile int columns = 0;

        static int width() {
            if (columns > 0) return columns - 2;
            try {
                return Integer.parseInt(System.getenv().getOrDefault("COLUMNS", "80").strip()) - 2;
            } catch (NumberFormatException e) {
                return 78;
            }
        }

        static List<String> wrap(List<String> parts, String indent, String prefix, int width) {
            List<String> lines = new ArrayList<>();
            List<String> line = new ArrayList<>();
            int len = prefix != null ? prefix.length() - 1 : indent.length() - 1;
            for (String part : parts) {
                if (len + 1 + part.length() > width && !line.isEmpty()) {
                    lines.add(indent + String.join(" ", line));
                    line = new ArrayList<>();
                    len = indent.length() - 1;
                }
                line.add(part);
                len += part.length() + 1;
            }
            if (!line.isEmpty()) lines.add(indent + String.join(" ", line));
            if (prefix != null && !lines.isEmpty()) lines.set(0, lines.get(0).substring(indent.length()));
            return lines;
        }

        static String metavar(Opt o) {
            return o.metavar != null ? o.metavar : o.choices != null ? "{" + String.join(",", o.choices) + "}" : o.dest.toUpperCase(Locale.ROOT);
        }

        String helpText() {
            List<String[]> pe = new ArrayList<>(), oe = new ArrayList<>();
            for (Pos p : pos) pe.add(new String[]{"  " + (p.choices != null ? "{" + String.join(",", p.choices) + "}" : p.metavar()), p.help});
            oe.add(new String[]{"  -h, --help", "show this help message and exit"});
            for (Opt o : opts) {
                String m = o.kind == Kind.FLAG ? "" : " " + metavar(o);
                oe.add(new String[]{"  " + String.join(", ", o.names.stream().map(n -> n + m).toList()), o.help});
            }
            int column = column(pe, oe);
            StringBuilder sb = new StringBuilder(usage()).append("\n\n");
            if (description != null) sb.append(fill(description, width())).append("\n\n");
            if (!pe.isEmpty()) {
                sb.append("positional arguments:\n");
                for (String[] e : pe) sb.append(line(e[0], e[1], column));
                sb.append('\n');
            }
            sb.append("options:\n");
            for (String[] e : oe) sb.append(line(e[0], e[1], column));
            return sb.toString();
        }

        /** textwrap.fill: whitespace collapsed, lines up to the width. */
        static String fill(String text, int width) {
            List<String> lines = new ArrayList<>();
            StringBuilder cur = new StringBuilder();
            for (String word : text.strip().split("\\s+")) {
                if (cur.length() > 0 && cur.length() + 1 + word.length() > width) {
                    lines.add(cur.toString());
                    cur.setLength(0);
                }
                cur.append(cur.length() > 0 ? " " : "").append(word);
            }
            lines.add(cur.toString());
            return String.join("\n", lines);
        }

        /** argparse's help column: after the longest entry, at most 24. */
        @SafeVarargs
        static int column(List<String[]>... groups) {
            int max = 0;
            for (List<String[]> g : groups) for (String[] e : g) max = Math.max(max, e[0].length());
            return Math.min(max + 2, 24);
        }

        /** An argparse help entry: the name, then the help wrapped in its column. */
        static String line(String head, String help, int column) {
            if (help == null || help.isEmpty()) return head + "\n";
            List<String> lines = List.of(fill(help, Math.max(width() - column, 11)).split("\n"));
            String pad = " ".repeat(column);
            StringBuilder sb = new StringBuilder(head.length() <= column - 2 ? String.format("%-" + column + "s", head) + lines.get(0) + "\n"
                    : head + "\n" + pad + lines.get(0) + "\n");
            for (String l : lines.subList(1, lines.size())) sb.append(pad).append(l).append('\n');
            return sb.toString();
        }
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
            .flag("--json", "print a JSON document instead of text");

    static final Map<String, Parser> COMMANDS = new LinkedHashMap<>();

    private static Parser sub(String name, String help) { return sub(name, help, null); }

    private static Parser sub(String name, String help, String description) {
        Parser p = new Parser("tornado-perf " + name, help, description);
        COMMANDS.put(name, p);
        return p;
    }

    private static Parser appArgs(Parser p) {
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
        agentPolicyArgs(sub("mcp", "agent API: Model Context Protocol server on stdin/stdout (for AI agents)"));
        agentPolicyArgs(sub("agent", "agent API from the command line: list the tools, or call one")
                .pos("action", "1", List.of("tools", "call"), null)
                .pos("tool", "?", null, "call: the tool name")
                .pos("arguments", "?", null, "call: the arguments as one JSON object")
                .flag("--full", "do not trim long results"));
    }

    private static Parser agentPolicyArgs(Parser p) {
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
        for (Opt o : MAIN.opts) parts.add("[" + o.names.get(0) + (o.kind == Kind.FLAG ? "" : " " + Parser.metavar(o)) + "]");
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
        for (Opt o : MAIN.opts) oe.add(new String[]{"  " + String.join(", ", o.names) + (o.kind == Kind.FLAG ? "" : " " + Parser.metavar(o)), o.help});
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
            else if (t.startsWith("--settings=") || t.startsWith("--tornado-sdk=") || t.equals("--json")) i++;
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
            for (Opt o : MAIN.opts) args.put(o.dest, o.dflt);
            while (i < list.size() && !COMMANDS.containsKey(list.get(i))) {
                String t = list.get(i);
                if (t.equals("-h") || t.equals("--help")) {
                    out.print(mainHelp());
                    return 0;
                }
                if (t.equals("--json")) {
                    args.put("json", true);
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
                    args.put(o.dest, v);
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
        } catch (IllegalArgumentException | IOException | UncheckedIOException e) {
            String[] described = described(e);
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
        String text = String.valueOf(t.getMessage());
        if (text.startsWith("Unknown goal")) return new String[]{text, "unknown-goal"};
        if (text.contains("needs `tornado-perf")) return new String[]{text, "goal-needs-command"};
        return new String[]{text, "error"};
    }

    /** As Python's str() of ValueError / FileNotFoundError. */
    static String message(Exception e) {
        return described(e)[0];
    }

    private int dispatch(String command) throws IOException {
        return switch (command) {
            case "system" -> system();
            case "project" -> project();
            case "run" -> runCmd();
            case "compare" -> compareCmd();
            case "sweep" -> sweep();
            case "app" -> app();
            case "trace" -> trace();
            case "collect" -> collect();
            case "jvms" -> jvms();
            case "attach" -> attach();
            case "report" -> report();
            case "gate" -> gate();
            case "remote" -> remote();
            case "baseline" -> baseline();
            case "goals" -> goals();
            case "rerun" -> rerun();
            case "advise" -> advise();
            case "diff" -> diffCmd();
            case "import" -> importCmd();
            case "sessions" -> sessionsCmd();
            case "validate" -> validate();
            case "mcp" -> AgentCli.mcp(this);
            case "agent" -> AgentCli.agent(this);
            default -> throw new IllegalStateException(command);
        };
    }

    // -- helpers -------------------------------------------------------------------------------------

    private boolean flag(String k) { return Boolean.TRUE.equals(a.get(k)); }

    private String str(String k) { return (String) a.get(k); }

    /** Python truthiness of a string option. */
    private boolean given(String k) {
        Object v = a.get(k);
        return v != null && !(v instanceof String s && s.isEmpty()) && !(v instanceof List<?> l && l.isEmpty());
    }

    @SuppressWarnings("unchecked")
    private List<String> strs(String k) { return a.get(k) == null ? null : (List<String>) a.get(k); }

    private void print(String s) { out.println(s); }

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

    private Environment discover() { return Environment.discover(settings); }

    private RunConfig appConfig(String name) throws IOException {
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
    private List<String> tools(String kind, Environment env, List<Target> targets, String mode) {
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

    private static Target target(Environment env, String key) {
        Target t = env.target(key);
        if (t == null) throw new Exit("Unknown target " + PyFormat.repr(key) + "; run `tornado-perf system` to list targets.", "unknown-target");
        return t;
    }

    private void learn(List<String> ids) throws IOException {
        for (String id : ids) {
            Session s = sessions.get(id);
            if (!s.project().isEmpty()) {
                try {
                    projects.get(s.project());
                    projects.learnTasks(s.project(), s);
                } catch (IOException | IllegalArgumentException ignored) {
                    // traces group by name, not by a saved project
                }
            }
        }
    }

    private List<Session> children(Session s) throws IOException {
        List<Session> out = new ArrayList<>();
        for (String c : s.children()) out.add(sessions.get(c));
        return out;
    }

    private ObjectNode sessionResult(Session session) throws IOException {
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

    private void printFindings(JsonNode advice) {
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
    private int sessionOutcome(Session session, ObjectNode data, String head) {
        emit(data, head + (session.message().isEmpty() ? "" : "\n  " + session.message()));
        if (!json) printFindings(data.get("advice"));
        return session.status().equals(Session.COMPLETED) ? 0 : 1;
    }

    // -- the commands --------------------------------------------------------------------------------

    private int system() {
        Environment env = discover();
        ArrayNode cards = env.availability();
        if (json) {
            ObjectNode o = Json.object();
            o.set("environment", env.toJson());
            o.set("tools", cards);
            emit(o, "");
            return 0;
        }
        Probes.Hardware hw = env.hardware;
        print("OS        " + hw.os() + " " + hw.osRelease() + " (" + hw.arch() + ")");
        print("CPU       " + hw.cpuModel() + " — " + (hw.coresPhysical() == null || hw.coresPhysical() == 0 ? "?" : hw.coresPhysical())
                + " cores / " + hw.coresLogical() + " threads");
        for (Probes.Gpu gpu : hw.gpus()) print("GPU       " + gpu.name() + " [" + gpu.vendor() + "]");
        print("TornadoVM " + (env.tornado.found ? (env.tornado.version.isEmpty() ? "?" : env.tornado.version) + " at " + env.tornado.sdk : "not found"));
        for (String e : env.tornado.errors) print("          ! " + e);
        print(env.jdk.found() ? "JDK       " + env.jdk.vendor() + " " + env.jdk.version() : "JDK       not found");
        print("\nTargets");
        for (Target t : env.targets()) {
            print("  " + ljust(t.key(), 12) + " " + t.label() + "  (" + t.vendor + " " + t.deviceType + (t.runtime.isEmpty() ? "" : ", " + t.runtime) + ")");
        }
        print("\nTools");
        for (JsonNode card : cards) {
            String version = card.path("status").path("version").asText("");
            print("  " + STATE_ICON.get(card.path("state").asText()) + " " + card.path("name").asText() + (version.isEmpty() ? "" : " " + version)
                    + ": " + card.path("summary").asText());
            String url = card.path("install").path("url").asText("");
            if (card.path("state").asText().equals("not_installed") && !url.isEmpty()) print("      install: " + url);
        }
        return 0;
    }

    private int project() throws IOException {
        switch (str("action")) {
            case "create" -> {
                if (str("path") == null) throw new IllegalArgumentException("Give the project folder or JAR: project create PATH");
                ObjectNode p = Projects.detect(Path.of(str("path")), !flag("no_build_tool"));
                if (given("name")) p.put("name", str("name"));
                p = projects.save(p);
                JsonNode cfg = p.path("config");
                String main = !Json.text(cfg, "main_class").isEmpty() ? Json.text(cfg, "main_class") : !Json.text(cfg, "jar").isEmpty() ? Json.text(cfg, "jar") : "?";
                StringBuilder text = new StringBuilder("Created project " + Json.text(p, "id") + " (" + Json.text(p, "source") + ")\n  main class: " + main + "\n");
                for (String n : Json.strings(p.get("notes"))) text.append("  note: ").append(n).append('\n');
                ObjectNode o = Json.object();
                o.set("project", p);
                emit(o, text.toString());
            }
            case "list" -> {
                List<ObjectNode> list = projects.list();
                ObjectNode o = Json.object();
                ArrayNode arr = o.putArray("projects");
                List<String> lines = new ArrayList<>();
                for (ObjectNode p : list) {
                    arr.add(p);
                    lines.add(ljust(Json.text(p, "id"), 36) + " " + ljust(Json.text(p, "source"), 8) + " " + Json.text(p, "name"));
                }
                emit(o, lines.isEmpty() ? "No projects." : String.join("\n", lines));
            }
            default -> {
                ObjectNode p = projects.get(str("path") == null ? "" : str("path"));
                List<Session> history = projects.history(Json.text(p, "id"), sessions);
                ObjectNode o = Json.object();
                o.set("project", p);
                ArrayNode ids = o.putArray("sessions");
                StringBuilder text = new StringBuilder(pyJson(p, 2)).append('\n');
                List<String> lines = new ArrayList<>();
                for (Session s : history) {
                    ids.add(s.id());
                    lines.add("  " + s.id() + " " + s.status());
                }
                emit(o, text + String.join("\n", lines));
            }
        }
        return 0;
    }

    private int runCmd() throws IOException {
        Environment env = discover();
        Target t = target(env, str("target"));
        Session session = new Runner(sessions).start(env, appConfig("cli"), t, tools("code", env, List.of(t), "run"), true);
        learn(List.of(session.id()));
        ObjectNode data = sessionResult(session);
        if (json) {
            emit(data, "");
        } else {
            Double w = session.wallTime();
            String wall = w != null && w != 0 ? PyFormat.fixed(w, 3) + " s (median of " + session.wallTimes().size() + ")" : "-";
            print(session.status() + ": session " + session.id() + "\n  wall time " + wall);
            if (!session.message().isEmpty()) print("  " + session.message());
            if (data.has("diff")) print("  vs previous run: " + data.get("diff").path("summary").asText());
            printFindings(data.get("advice"));
        }
        return session.status().equals(Session.COMPLETED) ? 0 : 1;
    }

    private List<Target> targets(Environment env) {
        List<Target> out = new ArrayList<>();
        for (String k : strs("target")) out.add(target(env, k));
        return out;
    }

    private int compareCmd() throws IOException {
        Environment env = discover();
        List<Target> targets = targets(env);
        Session parent = new Runner(sessions).startComparison(env, appConfig("cli"), targets, tools("code", env, targets, "compare"), true);
        learn(parent.children());
        ObjectNode data = sessionResult(parent);
        if (json) {
            emit(data, "");
            return 0;
        }
        for (JsonNode row : data.get("comparison").path("rows")) {
            double sp = row.path("speedup").asDouble(0), wt = row.path("wall_time_s").asDouble(0);
            String speed = sp != 0 ? PyFormat.fixed(sp, 2) + "x" : "-";
            String wall = wt != 0 ? PyFormat.fixed(wt, 3) + " s" : "-";
            print(ljust(row.path("label").asText(), 50) + " " + rjust(wall, 12) + " " + rjust(speed, 8) + "  " + row.path("status").asText());
        }
        for (JsonNode hint : Comparison.dropCovered(data.get("comparison").path("hints"), data.get("advice"))) {
            String t = hint.path("target").asText("");
            print("[" + hint.path("level").asText() + "] " + (t.isEmpty() ? "" : t + ": ") + hint.path("text").asText());
        }
        printFindings(data.get("advice"));
        return 0;
    }

    private int sweep() throws IOException {
        Environment env = discover();
        Sweeps.Spec spec = new Sweeps.Spec(str("param"), Sweeps.parseValues(str("values")), str("where"), str("template") == null ? "" : str("template"));
        List<Target> targets = targets(env);
        Session parent = Sweeps.start(new Runner(sessions), env, appConfig("cli"), targets, tools("code", env, targets, "sweep"), spec, true);
        learn(parent.children());
        ObjectNode data = sessionResult(parent);
        if (json) {
            emit(data, "");
            return 0;
        }
        JsonNode result = data.get("sweep");
        List<String> head = new ArrayList<>();
        for (JsonNode t : result.path("targets")) {
            String l = t.path("label").asText();
            head.add(rjust(l.substring(0, Math.min(22, l.length())), 24));
        }
        print(rjust(spec.parameter(), 10) + " " + String.join(" ", head));
        for (JsonNode row : result.path("rows")) {
            List<String> cells = new ArrayList<>();
            for (JsonNode t : result.path("targets")) {
                double v = row.path("times").path(t.path("key").asText()).asDouble(0);
                cells.add(rjust(v != 0 ? PyFormat.fixed(v, 3) + " s" : "-", 24));
            }
            print(rjust(row.path("value").asText(), 10) + " " + String.join(" ", cells));
        }
        for (JsonNode line : result.path("summary")) print(line.asText());
        return 0;
    }

    private List<String> sources() {
        if (given("source")) return strs("source");
        if (given("goal")) return Goals.tools(str("goal"), "app", null, null, null);
        return List.of("tornado-profiler", "jfr");
    }

    private int trace() throws IOException {
        List<String> rest = new ArrayList<>(strs("command_args"));
        if (!rest.isEmpty() && rest.get(0).equals("--")) rest.remove(0);
        String command = given("command") ? str("command") : rest.isEmpty() ? "" : Shell.join(rest);
        String ready = "none", value = "";
        for (String kind : List.of("url", "port", "log")) {
            if (given("ready_" + kind)) {
                ready = kind;
                value = str("ready_" + kind);
            }
        }
        ObjectNode cfg = Json.object();
        cfg.put("name", given("name") ? str("name") : "trace").put("command", command).put("shell", flag("shell"))
                .put("working_dir", given("cwd") ? str("cwd") : "");
        cfg.set("sources", Json.toArray(sources()));
        cfg.put("ready", ready).put("ready_value", value).put("workload", given("workload") ? str("workload") : "")
                .put("stop", str("stop")).put("stop_after_s", (Double) a.get("duration")).put("project", given("group") ? str("group") : "");
        Session session = Trace.start(new Runner(sessions), discover(), Trace.Config.fromJson(cfg), true);
        return sessionOutcome(session, sessionResult(session), session.status() + ": session " + session.id() + " · device: " + label(session));
    }

    private int app() throws IOException {
        Map<String, Apps.Recipe> recipes = Apps.loadRecipes(sessions.root());
        if (str("action").equals("list")) {
            ObjectNode o = Json.object();
            ArrayNode rows = o.putArray("apps");
            List<String> lines = new ArrayList<>();
            for (Apps.Recipe r : recipes.values()) {
                Map<String, String> values = Apps.resolve(r, null);
                ObjectNode x = r.toJson(values);
                List<String> problems = Apps.check(r, values);
                x.set("problems", Json.toArray(problems));
                ObjectNode choices = x.putObject("choices");
                for (JsonNode st : r.settings()) {
                    if (st.path("kind").asText().equals("file")) choices.set(st.path("id").asText(), Json.toArray(Apps.choices(st)));
                }
                rows.add(x);
                List<String> depths = new ArrayList<>();
                for (JsonNode d : x.path("depths")) depths.add(d.path("id").asText());
                lines.add(ljust(Json.text(x, "id"), 10) + " " + ljust(Json.text(x, "name"), 10) + " depths: " + String.join(", ", depths)
                        + (problems.isEmpty() ? "" : "\n           ! " + String.join(" ", problems)));
            }
            emit(o, String.join("\n", lines));
            return 0;
        }
        String id = str("app");
        if (id == null || id.isEmpty() || !recipes.containsKey(id)) throw new IllegalArgumentException("Choose an app: " + String.join(", ", recipes.keySet()));
        ObjectNode values = Json.object();
        for (String item : strs("set") == null ? List.<String>of() : strs("set")) {
            int eq = item.indexOf('=');
            if (eq < 0) throw new IllegalArgumentException("--set expects KEY=VALUE, not " + PyFormat.repr(item));
            values.put(item.substring(0, eq), item.substring(eq + 1));
        }
        Environment env = discover();
        ObjectNode cfg = Apps.traceConfig(recipes.get(id), str("depth"), values, env, given("name") ? str("name") : "", System.getenv());
        Session session = Trace.start(new Runner(sessions), env, Trace.Config.fromJson(cfg), true);
        ObjectNode data = sessionResult(session);
        JsonNode app = session.summaries() != null ? session.summaries().path("app") : Json.object();
        List<String> lines = new ArrayList<>(List.of(session.status() + ": session " + session.id() + " · " + label(session)));
        if (!session.message().isEmpty()) lines.add("  " + session.message());
        for (JsonNode row : app.path("metrics").path("rows")) {
            lines.add("  " + ljust(row.path("metric").asText(), 28) + " " + rjust(PyFormat.fixed(row.path("value").asDouble(0), 2), 10) + " "
                    + ljust(row.path("unit").asText(), 6) + " " + row.path("detail").asText());
        }
        for (JsonNode ph : app.path("steps").path("phases")) {
            lines.add("  " + ljust(ph.path("phase").asText(), 10) + " " + rjust(ph.path("steps").asText(), 5) + " steps · first "
                    + PyFormat.fixed(ph.path("first_ns").asDouble() / 1e6, 1) + " ms · median " + PyFormat.fixed(ph.path("median_ns").asDouble() / 1e6, 2)
                    + " ms · p90 " + PyFormat.fixed(ph.path("p90_ns").asDouble() / 1e6, 2) + " ms (device time)");
        }
        emit(data, String.join("\n", lines));
        if (!json) printFindings(data.get("advice"));
        return session.status().equals(Session.COMPLETED) ? 0 : 1;
    }

    private int collect() throws IOException {
        Runner runner = new Runner(sessions);
        Environment env = discover();
        if (str("action").equals("prepare")) {
            Object[] r = Trace.prepareCollect(runner, env, given("target") ? str("target") : "collect", sources());
            Session session = (Session) r[0];
            JsonNode how = (JsonNode) r[1];
            String text = "Session " + session.id() + " is waiting. Start your application with these JVM settings:\n\n  "
                    + how.path("posix_shell").asText() + "\n\n(PowerShell: " + how.path("powershell").asText() + ")\n(IDE VM options: "
                    + how.path("jvm_options").asText() + ")\n";
            if (how.path("needs_output").asBoolean()) text += "\nSend the application's output to: " + how.path("output_file").asText() + "\n";
            text += "\nWhen the application has stopped: tornado-perf collect finish " + session.id();
            ObjectNode o = Json.object();
            o.set("session", session.json());
            o.set("instructions", how);
            emit(o, text);
            return 0;
        }
        Session session = Trace.finishCollect(runner, env, str("target") == null ? "" : str("target"));
        return sessionOutcome(session, sessionResult(session), session.status() + ": session " + session.id());
    }

    private int jvms() {
        if (a.get("command_of") != null) {
            ObjectNode info = Attach.jvmCommand(discover(), (Integer) a.get("command_of"));
            StringBuilder text = new StringBuilder(info.path("command").asText());
            for (JsonNode n : info.path("notes")) text.append("\n# ").append(n.asText());
            String wd = info.path("working_dir").asText("");
            if (!wd.isEmpty()) text.append("\n# working directory: ").append(wd);
            ObjectNode o = Json.object();
            o.set("command", info);
            emit(o, text.toString());
            return 0;
        }
        List<Attach.Jvm> procs = Attach.listJvms(discover());
        ObjectNode o = Json.object();
        ArrayNode arr = o.putArray("jvms");
        List<String> lines = new ArrayList<>();
        for (Attach.Jvm p : procs) {
            arr.add(p.toJson());
            lines.add(rjust(p.pid(), 8) + "  " + (p.tornado() ? "[TornadoVM] " : "") + p.main());
        }
        emit(o, lines.isEmpty() ? "No JVMs found." : String.join("\n", lines));
        return 0;
    }

    private int attach() throws IOException {
        Environment env = discover();
        long pid = (Integer) a.get("pid");
        String main = Attach.listJvms(env).stream().filter(p -> p.pid() == pid).map(Attach.Jvm::main).findFirst().orElse("");
        if (main.isEmpty()) throw new IllegalArgumentException("No JVM with pid " + pid + " (see `tornado-perf jvms`).");
        Session session = Attach.start(new Runner(sessions), env, pid, main, tools("jvm", env, List.of(), "run"), (Double) a.get("duration"), "", true);
        return sessionOutcome(session, sessionResult(session), session.status() + ": session " + session.id());
    }

    private int report() throws IOException {
        Path out = Path.of(str("html"));
        Files.writeString(out, Report.renderSession(sessions, str("session"), null));
        ObjectNode o = Json.object();
        o.put("report", out.toString());
        emit(o, "Report written to " + out);
        return 0;
    }

    private int gate() throws IOException {
        Session baseline = null;
        String b = str("baseline");
        if (b != null && !b.isEmpty()) {
            if (b.endsWith(".zip")) {
                if (Files.isRegularFile(Path.of(b))) baseline = sessions.importZip(Path.of(b), true);  // missing: first run
            } else {
                baseline = sessions.get(b);
            }
        }
        Environment env = discover();
        RunConfig cfg = appConfig("gate");
        Object repeat = a.get("repeat");
        if (cfg.repetitions < 3 && (repeat == null || (Integer) repeat == 0)) cfg.repetitions = 3;  // a gate needs a median and the noise
        Target t = target(env, str("target"));
        Session session = new Runner(sessions).start(env, cfg, t, tools("code", env, List.of(t), "run"), true);
        if (baseline == null) baseline = Baselines.baselineFor(sessions, session);
        double threshold = (Double) a.get("threshold");
        ObjectNode result = Json.object();
        result.set("session", session.json());
        if (baseline != null) result.put("baseline", baseline.id()); else result.putNull("baseline");
        result.put("regression", false);
        int code = session.status().equals(Session.COMPLETED) ? 0 : 1;
        if (baseline != null && code == 0) {
            ObjectNode d = Comparison.diff(baseline, session);
            result.set("diff", d);
            JsonNode wall = null;
            for (JsonNode r : d.path("rows")) if (r.path("metric").asText().startsWith("Wall")) { wall = r; break; }
            Double bcv = baseline.wallTimeCv(), scv = session.wallTimeCv();
            double noise = Math.max(bcv == null ? 0 : bcv, scv == null ? 0 : scv);
            if (wall != null && wall.path("change").isNumber() && wall.get("change").asDouble() > Math.max(threshold, 2 * noise)) {
                result.put("regression", true);
                code = 2;
            }
        }
        if (given("report")) {
            Files.writeString(Path.of(str("report")), Report.renderSession(sessions, session.id(), baseline));
            result.put("report", str("report"));
        }
        if (given("save_baseline") && session.status().equals(Session.COMPLETED)) {
            sessions.exportZip(session.id(), Path.of(str("save_baseline")), env.jdk.jfr(), new ArrayList<>());
            result.put("saved_baseline", str("save_baseline"));
        }
        List<String> text = new ArrayList<>(List.of(session.status() + ": session " + session.id()));
        if (result.has("diff")) text.add(result.get("diff").path("summary").asText());
        if (result.get("regression").asBoolean()) {
            text.add("REGRESSION: wall time grew by more than " + PyFormat.pct0(threshold) + " (and more than the noise).");
        } else if (baseline == null) {
            text.add("No baseline given: nothing to compare (use --save-baseline to create one).");
        }
        emit(result, String.join("\n", text));
        return code;
    }

    private int remote() throws IOException {
        String command = settings.remoteCommand == null || settings.remoteCommand.isEmpty() ? "tornado-perf" : settings.remoteCommand;
        String host = str("host"), action = str("action");
        List<String> rest = strs("rest");
        if (action.equals("list")) {
            JsonNode list = Remote.listRemote(host, command);
            ObjectNode o = Json.object();
            o.put("host", host);
            o.set("sessions", list);
            List<String> lines = new ArrayList<>();
            for (JsonNode s : list) {
                lines.add(ljust(s.path("id").asText(), 48) + " " + ljust(s.path("kind").asText(), 10) + " " + ljust(s.path("status").asText(), 10)
                        + " " + s.path("name").asText());
            }
            emit(o, String.join("\n", lines));
            return 0;
        }
        if (action.equals("fetch")) {
            if (rest.isEmpty()) throw new IllegalArgumentException("Give the remote session id: remote HOST fetch SESSION");
            Session session = Remote.fetchById(host, rest.get(0), sessions, command);
            ObjectNode o = Json.object();
            o.set("session", session.json());
            o.put("folder", sessions.path(session.id()).toString());
            emit(o, "Fetched " + session.id() + " from " + host);
            return 0;
        }
        List<String> args = new ArrayList<>(List.of(action));
        args.addAll(rest);
        Object[] r = Remote.remoteSession(host, args, sessions, command);
        Session session = (Session) r[0];
        JsonNode remote = (JsonNode) r[1];
        ObjectNode data = sessionResult(session);
        ObjectNode rem = data.putObject("remote");
        rem.put("host", host);
        JsonNode rid = remote.path("session").path("id");
        if (rid.isMissingNode() || rid.isNull()) rem.putNull("session"); else rem.set("session", rid);
        return sessionOutcome(session, data, session.status() + ": session " + session.id() + " (captured on " + host + ", copied to "
                + data.get("folder").asText() + ")");
    }

    private int baseline() throws IOException {
        String id = str("session");
        Session session = sessions.get(id);
        ObjectNode o = Json.object();
        switch (str("action")) {
            case "set" -> {
                Baselines.set(sessions, id);
                o.put("baseline", id);
                emit(o, id + " is now the baseline for " + (session.project().isEmpty() ? session.name() : session.project()) + " on " + label(session));
            }
            case "clear" -> {
                Baselines.clear(sessions, id);
                o.putNull("baseline");
                emit(o, "Baseline cleared.");
            }
            default -> {
                Session base = Baselines.baselineFor(sessions, session);
                String current = Baselines.isBaseline(sessions, session) ? id : base != null ? base.id() : null;
                if (current == null) o.putNull("baseline"); else o.put("baseline", current);
                emit(o, current != null ? current : "No baseline for this project and device.");
            }
        }
        return 0;
    }

    private int goals() {
        ObjectNode o = Json.object();
        ArrayNode arr = o.putArray("goals");
        List<String> lines = new ArrayList<>();
        for (Goals.Goal g : Goals.GOALS) {
            arr.add(g.toJson());
            lines.add(ljust(g.id(), 10) + " " + ljust(g.name(), 26) + " [" + String.join(", ", g.targets()) + "]  " + g.question());
        }
        emit(o, String.join("\n", lines));
        return 0;
    }

    private int rerun() throws IOException {
        Runner runner = new Runner(sessions);
        Session started = runner.rerun(discover(), str("session"), null, flag("trust"));
        Session session = runner.waitFor(started.id());
        List<String> ids = new ArrayList<>(List.of(session.id()));
        ids.addAll(session.children());
        learn(ids);
        ObjectNode data = sessionResult(session);
        emit(data, session.status() + ": session " + session.id()
                + (data.has("diff") ? "\n  vs previous run: " + data.get("diff").path("summary").asText() : ""));
        return session.status().equals(Session.COMPLETED) ? 0 : 1;
    }

    private int advise() throws IOException {
        ObjectNode advice = Advisor.adviseSession(sessions, str("session"), null);
        if (json) {
            ObjectNode o = Json.object();
            o.set("advice", advice);
            emit(o, "");
        } else {
            printFindings(advice);
        }
        return 0;
    }

    /** f"{v:,.4g}" */
    static String g4(JsonNode v) {
        if (v == null || v.isNull() || v.isMissingNode()) return "-";
        String s = PyFormat.g(v.asDouble(), 4);
        if (s.contains("e") || s.contains("n") || s.contains("i")) return s;
        boolean neg = s.startsWith("-");
        String body = neg ? s.substring(1) : s;
        int dot = body.indexOf('.');
        String ip = dot < 0 ? body : body.substring(0, dot), fp = dot < 0 ? "" : body.substring(dot);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ip.length(); i++) {
            if (i > 0 && (ip.length() - i) % 3 == 0) sb.append(',');
            sb.append(ip.charAt(i));
        }
        return (neg ? "-" : "") + sb + fp;
    }

    /** f"{v:+.1%}" */
    static String signedPct1(double v) {
        String p = PyFormat.pct1(v);
        return p.startsWith("-") ? p : "+" + p;
    }

    private int diffCmd() throws IOException {
        Session before = sessions.get(str("before"));
        Session after = str("after").equals("latest") ? null : sessions.get(str("after"));
        if (after == null) {
            String key = before.target() == null ? "" : Json.text(before.target(), "key");
            after = sessions.list().stream().filter(s -> s.project().equals(before.project()) && s.kind().equals("run")
                    && (s.target() == null ? "" : Json.text(s.target(), "key")).equals(key) && !s.id().equals(before.id())).findFirst()
                    .orElseThrow(() -> new Exit("No later run of the same project and device.", "nothing-to-compare"));
        }
        ObjectNode result = Comparison.diff(before, after);
        List<String> lines = new ArrayList<>();
        for (JsonNode r : result.path("rows")) {
            String change = r.path("change").isNumber() ? signedPct1(r.get("change").asDouble()) : "";
            lines.add(ljust(r.path("metric").asText(), 28) + " " + rjust(g4(r.get("before")), 12) + " → " + ljust(g4(r.get("after")), 12) + " "
                    + ljust(r.path("unit").asText(), 3) + " " + change);
        }
        ObjectNode o = Json.object();
        o.set("diff", result);
        lines.add(result.path("summary").asText());
        emit(o, String.join("\n", lines));
        Double failAbove = (Double) a.get("fail_above");
        if (failAbove != null) {
            for (JsonNode r : result.path("rows")) {
                if (!r.path("metric").asText().startsWith("Wall")) continue;
                if (r.path("change").isNumber() && r.get("change").asDouble() > failAbove) {
                    err.println("Regression: wall time +" + PyFormat.pct1(r.get("change").asDouble()) + " > " + PyFormat.pct1(failAbove));
                    return 2;
                }
                break;
            }
        }
        return 0;
    }

    private int importCmd() throws IOException {
        Session session = sessions.importFile(Path.of(str("file")), str("tool"), null);
        ObjectNode o = Json.object();
        o.set("session", session.json());
        o.set("advice", Advisor.adviseSession(sessions, session.id(), null));
        emit(o, "Imported into session " + session.id());
        return 0;
    }

    private int sessionsCmd() throws IOException {
        List<String> ids = strs("ids");
        if ("delete".equals(str("action"))) return sessionsDelete(ids);
        if (!ids.isEmpty()) throw new IllegalArgumentException("Session ids go with 'sessions delete'.");
        String project = str("project");
        ObjectNode o = Json.object();
        o.put("folder", sessions.root().toString());
        ArrayNode arr = o.putArray("sessions");
        List<String> lines = new ArrayList<>();
        for (Session s : sessions.list()) {
            if (project != null && !project.isEmpty() && !s.project().equals(project)) continue;
            ObjectNode r = arr.addObject();
            r.put("id", s.id()).put("name", s.name()).put("kind", s.kind()).put("status", s.status()).put("project", s.project())
                    .put("target", s.target() == null ? "" : Json.text(s.target(), "label"));
            Double w = s.wallTime();
            if (w == null) r.putNull("wall_time_s"); else r.put("wall_time_s", w);
            lines.add(ljust(s.id(), 48) + " " + ljust(s.kind(), 10) + " " + ljust(s.status(), 10) + " " + s.name());
        }
        emit(o, String.join("\n", lines));
        return 0;
    }

    private int sessionsDelete(List<String> ids) throws IOException {
        Double older = (Double) a.get("older_than");
        if (ids.isEmpty() && !flag("failed") && older == null) {
            throw new IllegalArgumentException("Say what to delete: session ids, --failed and/or --older-than (e.g. 30d).");
        }
        Cleanup.Plan todo = Cleanup.plan(sessions, ids, flag("failed"), older, List.of());
        List<String> lines = new ArrayList<>();
        for (ObjectNode d : todo.delete()) {
            lines.add(ljust(Json.text(d, "id"), 48) + " " + ljust(Json.text(d, "status"), 10) + " " + rjust(Cleanup.humanBytes(d.path("bytes").asDouble()), 9)
                    + "  " + Json.text(d, "reason"));
        }
        for (ObjectNode k : todo.keep()) lines.add("keep " + ljust(Json.text(k, "id"), 43) + " " + Json.text(k, "reason"));
        String summary = todo.delete().size() + " session(s), " + Cleanup.humanBytes(todo.bytes());
        if (flag("dry_run") || todo.delete().isEmpty()) {
            ObjectNode o = Json.object();
            o.put("dry_run", true);
            o.setAll(plan(todo));
            lines.add(todo.delete().isEmpty() ? "Nothing to delete." : "Would delete " + summary + ".");
            emit(o, String.join("\n", lines));
            return 0;
        }
        if (!flag("yes")) {
            BufferedReader in = console;
            if (json || in == null) throw new IllegalArgumentException("Add --yes to delete without asking (or --dry-run to see what would go).");
            print(String.join("\n", lines));
            out.print("Delete " + summary + "? [y/N] ");
            out.flush();
            String answer = in.readLine();
            answer = answer == null ? "" : answer.strip().toLowerCase(Locale.ROOT);
            if (!answer.equals("y") && !answer.equals("yes")) {
                print("Nothing deleted.");
                return 1;
            }
        }
        ObjectNode done = Cleanup.apply(sessions, todo);
        ObjectNode o = plan(todo);
        o.setAll(done);
        o.remove("size");
        emit(o, "Deleted " + summary + ".");
        return 0;
    }

    /** The plan as the Python edition's Plan.to_dict (the app adds a readable size; the command line does not). */
    private static ObjectNode plan(Cleanup.Plan todo) {
        ObjectNode o = todo.toJson();
        o.remove("size");
        return o;
    }

    private int validate() throws IOException {
        Environment env = discover();
        RunConfig config = given("app") || given("project") ? appConfig("validation") : Validation.defaultApp();
        Consumer<String> progress = json ? s -> { } : this::print;
        ObjectNode report = Validation.validate(env, sessions, config, strs("tool"), flag("include_unsupported"), progress);
        Path[] files = Validation.writeReport(report, Path.of(str("out")));
        ObjectNode o = Json.object();
        o.set("report", report);
        o.set("files", Json.toArray(List.of(files[1].toString(), files[0].toString())));
        emit(o, "Report written to " + files[1] + " and " + files[0]);
        return 0;
    }

    // -- JSON as Python's json.dumps writes it (ensure_ascii, ": " and ", ") -----------------------------

    static String pyJson(JsonNode n, int indent) {
        StringBuilder sb = new StringBuilder();
        pyJson(sb, n, indent, 0);
        return sb.toString();
    }

    private static void pyJson(StringBuilder sb, JsonNode n, int indent, int level) {
        if (n == null || n.isNull() || n.isMissingNode()) {
            sb.append("null");
        } else if (n.isTextual()) {
            pyString(sb, n.asText());
        } else if (n.isBoolean()) {
            sb.append(n.asBoolean() ? "true" : "false");
        } else if (n.isIntegralNumber()) {
            sb.append(n.bigIntegerValue());
        } else if (n.isNumber()) {
            double d = n.doubleValue();
            sb.append(Double.isNaN(d) ? "NaN" : Double.isInfinite(d) ? (d > 0 ? "Infinity" : "-Infinity") : PyFormat.repr(d));
        } else if (n.isArray() || n.isObject()) {
            boolean obj = n.isObject();
            if (n.isEmpty()) {
                sb.append(obj ? "{}" : "[]");
                return;
            }
            sb.append(obj ? '{' : '[');
            String pad = indent < 0 ? "" : "\n" + " ".repeat(indent * (level + 1));
            boolean first = true;
            if (obj) {
                for (var it = n.fields(); it.hasNext(); ) {
                    var e = it.next();
                    sb.append(first ? "" : ",").append(indent < 0 && !first ? " " : "").append(pad);
                    pyString(sb, e.getKey());
                    sb.append(": ");
                    pyJson(sb, e.getValue(), indent, level + 1);
                    first = false;
                }
            } else {
                for (JsonNode x : n) {
                    sb.append(first ? "" : ",").append(indent < 0 && !first ? " " : "").append(pad);
                    pyJson(sb, x, indent, level + 1);
                    first = false;
                }
            }
            if (indent >= 0) sb.append('\n').append(" ".repeat(indent * level));
            sb.append(obj ? '}' : ']');
        } else {
            sb.append(n.toString());
        }
    }

    private static void pyString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20 || c > 0x7e) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        sb.append('"');
    }
}
