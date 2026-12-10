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
 * The argument parser of {@code tornado-perf}: argparse's rules for what this command line uses (usage and help texts,
 * errors on stderr with exit code 2), so the texts are those the CLI contract was written with.
 */
final class ArgParse {
    private ArgParse() {}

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
                    case "days" -> Cli.days(v);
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
}
