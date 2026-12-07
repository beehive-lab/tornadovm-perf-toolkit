// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Structured code hints for findings that map onto TornadoVM API calls (a port of agent/hints.py): where in the
 * program's Java sources the change goes (file, line, the line as it is) and what to write instead.
 */
public final class AgentHints {
    private AgentHints() {}

    static final Set<String> SKIP_DIRS = Set.of(".git", "target", "build", "out", ".gradle", ".idea", "node_modules", ".mvn");
    static final int MAX_FILES = 3000;
    static final long MAX_BYTES = 2_000_000;
    static final Pattern TRANSFER_IN = Pattern.compile("transferToDevice\\s*\\(\\s*DataTransferMode\\.EVERY_EXECUTION");
    static final Pattern TRANSFER_OUT = Pattern.compile("transferToHost\\s*\\(\\s*DataTransferMode\\.EVERY_EXECUTION");
    static final Pattern NEW_PLAN = Pattern.compile("new\\s+TornadoExecutionPlan\\s*\\(");
    static final Pattern NEW_GRAPH = Pattern.compile("new\\s+TaskGraph\\s*\\(");
    static final Pattern LOOP = Pattern.compile("^\\s*(for|while)\\s*\\(|\\.forEach\\s*\\(");
    static final Pattern DOUBLE = Pattern.compile("\\bDoubleArray\\b|\\bdouble\\b");
    static final Pattern WORKER_GRID = Pattern.compile("new\\s+WorkerGrid[123]D\\s*\\(");
    static final Pattern LOCAL_WORK = Pattern.compile("\\.setLocalWork\\s*\\(");
    static final List<String> API_FINDINGS = List.of("transfers-dominate", "repeated-transfers", "first-run-cost", "plan-rebuilt",
            "wrong-default-device", "fp64-on-gpu", "low-occupancy", "device-idle");

    static List<Path> javaFiles(List<Path> roots) {
        List<Path> out = new ArrayList<>();
        for (Path root : roots) {
            try {
                Files.walkFileTree(root, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                        String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                        if (!dir.equals(root) && (SKIP_DIRS.contains(name) || name.startsWith("."))) return FileVisitResult.SKIP_SUBTREE;
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        if (file.toString().endsWith(".java") && attrs.size() <= MAX_BYTES) out.add(file);
                        return out.size() >= MAX_FILES ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException exc) { return FileVisitResult.CONTINUE; }
                });
            } catch (IOException ignored) {
                // unreadable folder
            }
        }
        out.sort(null);  // a stable order (Python walks in directory order)
        return out;
    }

    static List<String> lines(Path p) {
        try {
            return new String(Files.readAllBytes(p), StandardCharsets.UTF_8).lines().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    static String shown(Path path, Path root) {
        return path.startsWith(root) ? root.relativize(path).toString().replace('\\', '/') : path.toString();
    }

    static ObjectNode edit(Path path, Path root, int number, String line, String suggested, String when) {
        ObjectNode o = Json.object();
        o.put("file", shown(path, root)).put("path", path.toString()).put("line", number).put("current", line.strip())
                .put("suggested", suggested.strip()).put("when", when);
        return o;
    }

    static String indent(String line) {
        return line.substring(0, line.length() - line.stripLeading().length());
    }

    /** Where {@code pkg.Class.method} is declared: {method, path, line}, or null. */
    static ObjectNode methodLocation(Map<Path, List<String>> files, String method) {
        int dot = method.lastIndexOf('.');
        if (dot < 0) return null;
        String cls = method.substring(0, dot), name = method.substring(dot + 1);
        String simple = cls.substring(cls.lastIndexOf('.') + 1).split("\\$")[0];
        Pattern decl = Pattern.compile("\\b(static\\s+)?[\\w<>\\[\\], ]+\\s+" + Pattern.quote(name) + "\\s*\\(");
        for (Map.Entry<Path, List<String>> e : files.entrySet()) {
            String file = e.getKey().getFileName().toString();
            if (!file.substring(0, file.length() - ".java".length()).equals(simple)) continue;
            List<String> ls = e.getValue();
            for (int i = 0; i < ls.size(); i++) {
                String line = ls.get(i), st = line.strip();
                if (decl.matcher(line).find() && !st.startsWith("//") && !st.startsWith("*") && !st.startsWith("return ")
                        && !line.split("\\(", 2)[0].contains(";")) {
                    ObjectNode o = Json.object();
                    o.put("method", method).put("path", e.getKey().toString()).put("line", i + 1);
                    return o;
                }
            }
        }
        return null;
    }

    /** {"edits": [...], "kernels": [...], "searched": [...]} for one finding (as in the advice document). */
    public static ObjectNode codeHints(JsonNode finding, List<Path> rootsIn) {
        List<Path> roots = rootsIn.stream().filter(Files::isDirectory).toList();
        ObjectNode out = Json.object();
        if (roots.isEmpty()) {
            out.putArray("edits");
            out.putArray("kernels");
            out.putArray("searched");
            out.put("note", "No source folder known: register the program as a project (its folder is searched).");
            return out;
        }
        Map<Path, List<String>> files = new LinkedHashMap<>();
        for (Path p : javaFiles(roots)) files.put(p, lines(p));
        Map<Path, Path> rootOf = new LinkedHashMap<>();
        for (Path p : files.keySet()) rootOf.put(p, roots.stream().filter(p::startsWith).findFirst().orElse(roots.get(0)));
        List<ObjectNode> edits = new ArrayList<>();
        String fid = finding.path("id").asText();
        java.util.function.BiConsumer<Pattern, Object[]> scan = (pattern, how) -> {
            @SuppressWarnings("unchecked") UnaryOperator<String> make = (UnaryOperator<String>) how[0];
            files.forEach((path, ls) -> {
                for (int i = 0; i < ls.size(); i++) {
                    if (pattern.matcher(ls.get(i)).find()) edits.add(edit(path, rootOf.get(path), i + 1, ls.get(i), make.apply(ls.get(i)), (String) how[1]));
                }
            });
        };
        switch (fid) {
            case "transfers-dominate", "repeated-transfers" -> {
                scan.accept(TRANSFER_IN, new Object[]{(UnaryOperator<String>) s -> s.replace("EVERY_EXECUTION", "FIRST_EXECUTION"),
                        "for inputs the program does not change between executions of the plan"});
                scan.accept(TRANSFER_OUT, new Object[]{(UnaryOperator<String>) s -> s.replace("EVERY_EXECUTION", "UNDER_DEMAND"),
                        "for results the host reads only after the last execution; then call executionResult.transferToHost(...) where it needs them"});
            }
            case "first-run-cost" -> scan.accept(NEW_PLAN, new Object[]{(UnaryOperator<String>) s -> s.stripTrailing() + "\n" + indent(s)
                    + "plan.withPreCompilation(); // compile before timing",
                    "compile the kernels before the timed executions (or execute once as a warm-up)"});
            case "plan-rebuilt" -> files.forEach((path, ls) -> {
                for (int i = 0; i < ls.size(); i++) {
                    String line = ls.get(i);
                    if (NEW_PLAN.matcher(line).find() || NEW_GRAPH.matcher(line).find()) {
                        boolean inLoop = false;
                        for (int j = Math.max(0, i - 15); j < i; j++) if (LOOP.matcher(ls.get(j)).find()) inLoop = true;
                        edits.add(edit(path, rootOf.get(path), i + 1, line,
                                "// create the task graph and the execution plan once, before the loop, and call plan.execute() in the loop",
                                inLoop ? "inside a loop" : "if this runs more than once"));
                    }
                }
            });
            case "wrong-default-device" -> {
                Matcher m = Pattern.compile("getDevice\\((\\d+),\\s*(\\d+)\\)").matcher(finding.path("snippet").asText(""));
                boolean found = m.find();
                String d = found ? m.group(1) : "<driver>", dv = found ? m.group(2) : "<device>";
                scan.accept(NEW_PLAN, new Object[]{(UnaryOperator<String>) s -> s.stripTrailing() + "\n" + indent(s)
                        + "plan.withDevice(TornadoExecutionPlan.getDevice(" + d + ", " + dv + "));",
                        "to run on the fastest device of the comparison"});
            }
            case "low-occupancy", "device-idle" -> {
                scan.accept(LOCAL_WORK, new Object[]{(UnaryOperator<String>) s -> s.replaceAll("setLocalWork\\s*\\([^)]*\\)", "setLocalWork(wg, 1, 1)"),
                        "with wg from the program's arguments, to sweep it (start_profile kind sweep, sweep.param wg)"});
                if (edits.isEmpty()) {
                    scan.accept(WORKER_GRID, new Object[]{(UnaryOperator<String>) s -> s.stripTrailing() + "\n" + indent(s)
                            + "grid.setLocalWork(wg, 1, 1); // wg: a program argument, swept by the toolkit", "set the local work size explicitly, to sweep it"});
                }
                if (edits.isEmpty()) {
                    scan.accept(NEW_PLAN, new Object[]{(UnaryOperator<String>) s -> indent(s) + "WorkerGrid grid = new WorkerGrid1D(n); // n: the global size\n"
                            + indent(s) + "grid.setLocalWork(wg, 1, 1); // wg: a program argument, swept by the toolkit\n" + s.stripTrailing() + "\n"
                            + indent(s) + "plan.withGridScheduler(new GridScheduler(\"graph.task\", grid));",
                            "TornadoVM chooses the work-group size by default; set it to tune occupancy (use the task's graph.task name)"});
                }
            }
            case "fp64-on-gpu" -> {
                for (JsonNode t : finding.path("tasks")) {
                    ObjectNode loc = methodLocation(files, t.path("method").asText(""));
                    if (loc == null) continue;
                    Path path = Path.of(loc.get("path").asText());
                    List<String> ls = files.get(path);
                    int start = loc.get("line").asInt(), end = Math.min(ls.size(), start + 60);
                    for (int i = start; i <= end; i++) {
                        String line = ls.get(i - 1);
                        if (DOUBLE.matcher(line).find()) {
                            edits.add(edit(path, rootOf.get(path), i, line,
                                    line.replace("DoubleArray", "FloatArray").replaceAll("\\bdouble\\b", "float"),
                                    "if single precision is accurate enough for the results"));
                        }
                    }
                }
            }
            default -> { }
        }
        ArrayNode kernels = Json.array();
        for (JsonNode t : finding.path("tasks")) {
            ObjectNode loc = methodLocation(files, t.path("method").asText(""));
            if (loc == null) continue;
            Path path = Path.of(loc.get("path").asText());
            loc.put("file", shown(path, rootOf.get(path)));
            kernels.add(loc);
        }
        ArrayNode e = out.putArray("edits");
        edits.stream().limit(20).forEach(e::add);
        out.set("kernels", kernels);
        out.set("searched", Json.toArray(roots.stream().map(Path::toString).toList()));
        out.put("files", files.size());
        if (edits.isEmpty() && API_FINDINGS.contains(fid)) out.put("note", "No matching code found in the sources; use the snippet in the finding.");
        return out;
    }
}
