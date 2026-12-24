// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.viz;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A TornadoVM bytecode log (--printBytecodes): one block of bytecodes per task-graph execution,
 * as operations, memory objects and the dependencies between task graphs. A port of TornadoViz's
 * TornadoVisualizer (parsing and analyses; the charts are in {@link VizCharts}).
 */
public final class TornadoViz {
    public static final class Operation {
        public final String operation;
        public final List<String> objects = new ArrayList<>();
        public long size, batchSize;
        public String taskName = "";
        public int eventList = -1;
        public String status = "";

        Operation(String operation) { this.operation = operation; }
    }

    public static final class MemoryObject {
        public final String objectId, objectType;
        public long size;
        public String allocatedInGraph, currentStatus;
        public int allocationOpIndex, deallocationOpIndex = -1;
        public final Set<String> usedInGraphs = new LinkedHashSet<>();
        public final List<Object[]> transferHistory = new ArrayList<>();  // type, graph id, op index

        MemoryObject(String id, String type, long size, String graph, String status, int allocIndex) {
            this.objectId = id;
            this.objectType = type;
            this.size = size;
            this.allocatedInGraph = graph;
            this.currentStatus = status;
            this.allocationOpIndex = allocIndex;
        }
    }

    public static final class TaskGraph {
        public final String graphId, device, thread;
        public final List<Operation> operations = new ArrayList<>();
        public final Map<String, List<String>> dependencies = new LinkedHashMap<>();  // graph -> object hashes
        public final Set<String> objectsProduced = new LinkedHashSet<>(), objectsConsumed = new LinkedHashSet<>();
        public List<String> tasks = new ArrayList<>();

        TaskGraph(String id, String device, String thread) {
            this.graphId = id;
            this.device = device;
            this.thread = thread;
        }
    }

    public final List<TaskGraph> taskGraphs = new ArrayList<>();
    public final Map<String, MemoryObject> memoryObjects = new LinkedHashMap<>();
    public final List<Map<String, Object>> bytecodeDetails = new ArrayList<>();
    /** Dependency edges: from graph, to graph, label (as networkx' DiGraph: one edge per pair, the last label wins). */
    public final Map<String, String[]> edges = new LinkedHashMap<>();

    public static final Pattern ANSI = Pattern.compile("\\x1b\\[[0-9;?]*[ -/]*[@-~]");
    static final int F = Pattern.UNICODE_CHARACTER_CLASS;
    static final Pattern SECTION = Pattern.compile("Interpreter instance running bytecodes for\\s*:?(.*?)bc:\\s+END", Pattern.DOTALL | Pattern.CASE_INSENSITIVE | F);
    static final Pattern GRAPH_NAME = Pattern.compile("task ([\\w.]+)\\.", F);
    static final Pattern DEVICE = Pattern.compile("^\\s*(.+?)\\s+Running in thread:\\s*(.*?)\\s*$", Pattern.MULTILINE | F);
    static final Pattern BC = Pattern.compile("bc:\\s+(\\w+)\\s+(.*?)$", Pattern.MULTILINE | F);

    /** Parse a log; terminal colour codes (printed by some TornadoVM builds) are ignored. */
    public static TornadoViz load(String log) {
        TornadoViz v = new TornadoViz();
        String text = ANSI.matcher(log).replaceAll("");
        Matcher m = SECTION.matcher(text);
        int i = 0;
        while (m.find()) {
            String section = m.group(1);
            Matcher name = GRAPH_NAME.matcher(section);
            v.parseTaskGraph(section, name.find() ? name.group(1) : "TaskGraph_" + i);
            i++;
        }
        v.buildDependencies();
        return v;
    }

    void parseTaskGraph(String section, String graphId) {
        Matcher d = DEVICE.matcher(section);
        TaskGraph g = d.find() ? new TaskGraph(graphId, d.group(1).strip(), d.group(2).strip())
                : new TaskGraph(graphId, "Unknown Device", "Unknown Thread");
        int global = 0;
        for (TaskGraph x : taskGraphs) global += x.operations.size();
        LinkedHashSet<String> tasks = new LinkedHashSet<>();
        Matcher bc = BC.matcher(section);
        while (bc.find()) {
            String type = bc.group(1), details = bc.group(2);
            Operation op = parseOperation(type, details);
            g.operations.add(op);
            if (type.equals("LAUNCH") && !op.taskName.isEmpty()) tasks.add(op.taskName);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("TaskGraph", graphId);
            row.put("Operation", type);
            row.put("Details", details);
            row.put("GlobalIndex", global++);
            row.put("Objects", String.join(", ", op.objects));
            row.put("TaskName", op.taskName);
            bytecodeDetails.add(row);
            processOperation(op, g);
        }
        g.tasks = tasks.isEmpty() ? new ArrayList<>(List.of(graphId + "_main")) : new ArrayList<>(tasks);
        taskGraphs.add(g);
    }

    static final Pattern ALLOC = Pattern.compile("([\\w.]+@[0-9a-f]+) on\\s+.*?, size=(\\d+), batchSize=(\\d+)", F);
    static final Pattern TRANSFER = Pattern.compile("\\[(0x[0-9a-f]+|Object Hash Code=0x[0-9a-f]+)\\] ([\\w.]+@[0-9a-f]+) on\\s+.*?, size=(\\d+), batchSize=(\\d+)", F);
    static final Pattern EVENT_SIGNED = Pattern.compile("\\[event list=(-?\\d+)\\]");
    static final Pattern LAUNCH = Pattern.compile("task ([\\w.]+) - ([\\w.]+) on", F);
    static final Pattern EVENT = Pattern.compile("\\[event list=(\\d+)\\]");
    static final Pattern DEALLOC = Pattern.compile("\\[(0x[0-9a-f]+)\\] ([\\w.]+@[0-9a-f]+) \\[Status:\\s+([\\w\\s]+)\\]", F);
    static final Pattern ON_DEVICE = Pattern.compile("\\[(0x[0-9a-f]+)\\] ([\\w.]+@[0-9a-f]+)", F);
    static final Pattern BARRIER = Pattern.compile("event-list (\\d+)");

    static Operation parseOperation(String type, String details) {
        Operation op = new Operation(type);
        Matcher m;
        if (type.equals("ALLOC")) {
            m = ALLOC.matcher(details);
            if (m.find()) {
                op.objects.add(m.group(1));
                op.size = Long.parseLong(m.group(2));
                op.batchSize = Long.parseLong(m.group(3));
            }
        } else if (type.startsWith("TRANSFER")) {
            m = TRANSFER.matcher(details);
            if (m.find()) {
                op.objects.add(m.group(2));
                op.size = Long.parseLong(m.group(3));
                op.batchSize = Long.parseLong(m.group(4));
                Matcher e = EVENT_SIGNED.matcher(details);
                if (e.find()) op.eventList = Integer.parseInt(e.group(1));
            }
        } else if (type.equals("LAUNCH")) {
            m = LAUNCH.matcher(details);
            if (m.find()) {
                op.taskName = m.group(1);
                Matcher e = EVENT.matcher(details);
                if (e.find()) op.eventList = Integer.parseInt(e.group(1));
            }
        } else if (type.equals("DEALLOC")) {
            m = DEALLOC.matcher(details);
            if (m.find()) {
                op.objects.add(m.group(2));
                op.status = m.group(3).strip();
            }
        } else if (type.equals("ON_DEVICE_BUFFER") || type.equals("ON_DEVICE")) {
            m = ON_DEVICE.matcher(details);
            if (m.find()) op.objects.add(m.group(2));
        } else if (type.equals("BARRIER")) {
            m = BARRIER.matcher(details);
            if (m.find()) op.eventList = Integer.parseInt(m.group(1));
        }
        return op;
    }

    void processOperation(Operation op, TaskGraph g) {
        String type = op.operation;
        int index = g.operations.size() - 1;
        for (String ref : op.objects) {
            String hash = hash(ref), objType = type(ref);
            MemoryObject obj = memoryObjects.get(hash);
            if (type.equals("ALLOC")) {
                if (obj == null) {
                    memoryObjects.put(hash, new MemoryObject(hash, objType, op.size, g.graphId, "Allocated", index));
                    g.objectsProduced.add(hash);
                }
            } else if (type.startsWith("TRANSFER")) {
                if (obj != null) {
                    obj.transferHistory.add(new Object[]{type, g.graphId, index});
                    obj.currentStatus = "Transferred";
                    obj.usedInGraphs.add(g.graphId);
                    if (type.startsWith("TRANSFER_HOST_TO_DEVICE")) g.objectsConsumed.add(hash);
                }
            } else if (type.equals("DEALLOC")) {
                if (obj != null) {
                    obj.currentStatus = "Deallocated (" + op.status + ")";
                    obj.deallocationOpIndex = index;
                    if (op.status.contains("Persisted")) g.objectsProduced.add(hash);  // future graphs can use it
                }
            } else if (type.equals("ON_DEVICE_BUFFER") || type.equals("ON_DEVICE")) {
                if (obj != null) {  // reused from a previous graph
                    obj.usedInGraphs.add(g.graphId);
                    g.objectsConsumed.add(hash);
                    for (TaskGraph prev : taskGraphs) {
                        if (prev.objectsProduced.contains(hash)) g.dependencies.computeIfAbsent(prev.graphId, k -> new ArrayList<>()).add(hash);
                    }
                } else {
                    memoryObjects.put(hash, new MemoryObject(hash, objType, 0, g.graphId, "On Device", index));
                }
            }
        }
        if (!bytecodeDetails.isEmpty()) {
            List<String> formatted = new ArrayList<>();
            for (String ref : op.objects) formatted.add(format(ref));
            bytecodeDetails.get(bytecodeDetails.size() - 1).put("Objects", String.join(", ", formatted));
        }
    }

    static final Pattern HASH = Pattern.compile("@([0-9a-f]+)");

    public static String hash(String ref) {
        Matcher m = HASH.matcher(ref);
        return m.find() ? m.group(1) : ref;
    }

    /** A meaningful type name: TornadoVM arrays, vectors, matrices, tensors, else the last part. */
    public static String type(String ref) {
        if (ref.contains(":")) return ref.split(":", -1)[0];
        String part = ref.contains("@") ? ref.split("@", -1)[0] : ref;
        String[] components = part.split("\\.", -1);
        for (int i = components.length - 1; i >= 0; i--) {
            String c = components[i];
            if (c.endsWith("Array") || c.startsWith("Vector") || c.startsWith("Matrix") || c.startsWith("Tensor")
                    || List.of("KernelContext", "TornadoCollectionInterface", "TornadoMatrixInterface").contains(c)) return c;
        }
        return components[components.length - 1];
    }

    static String head(String s, int n) { return s.length() <= n ? s : s.substring(0, n); }

    static String format(String ref) { return type(ref) + "@" + head(hash(ref), 8); }

    String findObjectType(String hash, TaskGraph g, String depGraphId) {
        MemoryObject obj = memoryObjects.get(hash);
        if (obj != null) return type(obj.objectType);
        for (Operation op : g.operations) for (String ref : op.objects) if (hash(ref).equals(hash)) return type(ref);
        for (TaskGraph src : taskGraphs) {
            if (!src.graphId.equals(depGraphId)) continue;
            for (Operation op : src.operations) for (String ref : op.objects) if (hash(ref).equals(hash)) return type(ref);
            break;
        }
        return "Unknown";
    }

    /** Nodes: first appearance of each graph id; edges: producer -> consumer with the shared objects. */
    public final Map<String, String[]> nodes = new LinkedHashMap<>();  // id -> {tasks, operations}

    void buildDependencies() {
        for (TaskGraph g : taskGraphs) nodes.put(g.graphId, new String[]{String.join(", ", g.tasks), String.valueOf(g.operations.size())});
        for (TaskGraph g : taskGraphs) {
            for (Map.Entry<String, List<String>> e : g.dependencies.entrySet()) {
                if (e.getValue().isEmpty()) continue;
                List<String> details = new ArrayList<>();
                for (String h : e.getValue()) details.add(findObjectType(h, g, e.getKey()) + "@" + head(h, 6));
                java.util.Collections.sort(details);
                nodes.putIfAbsent(e.getKey(), new String[]{"", "0"});
                edges.put(e.getKey() + "\u0000" + g.graphId, new String[]{e.getKey(), g.graphId, String.join("\n", details)});
            }
        }
    }

    // -- analyses ----------------------------------------------------------------------------------

    /** Headline counts: one block of bytecodes per task-graph execution. */
    public Map<String, Long> summaryMetrics() {
        long executions = taskGraphs.size(), operations = 0, launches = 0, deps = 0;
        Set<String> ids = new LinkedHashSet<>(), tasks = new LinkedHashSet<>();
        for (TaskGraph g : taskGraphs) {
            ids.add(g.graphId);
            operations += g.operations.size();
            deps += g.dependencies.size();
            for (String t : g.tasks) if (!t.endsWith("_main")) tasks.add(t);
            for (Operation op : g.operations) if (op.operation.equals("LAUNCH")) launches++;
        }
        Map<String, Long> m = new LinkedHashMap<>();
        m.put("task graphs", (long) ids.size());
        m.put("executions", executions);
        m.put("tasks", (long) tasks.size());
        m.put("kernel launches", launches);
        m.put("operations", operations);
        m.put("operations per execution", executions == 0 ? 0 : Math.round(roundHalfEven((double) operations / executions)));
        m.put("objects", (long) memoryObjects.size());
        m.put("dependencies", deps);
        return m;
    }

    /** Python's round(): half to even. */
    static double roundHalfEven(double v) { return Math.rint(v); }

    /** All bytecodes, in log order: TaskGraph, Operation, TaskName, Objects, GlobalIndex, Details. */
    public List<Map<String, Object>> bytecodeView(int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> d : bytecodeDetails) {
            if (out.size() >= limit) break;
            Map<String, Object> r = new LinkedHashMap<>();
            for (String k : List.of("TaskGraph", "Operation", "TaskName", "Objects", "GlobalIndex", "Details")) r.put(k, d.get(k));
            out.add(r);
        }
        return out;
    }

    static String mb(long bytes) { return String.format(Locale.ROOT, "%s", new java.math.BigDecimal(bytes / (1024.0 * 1024.0)).setScale(2, java.math.RoundingMode.HALF_EVEN).toPlainString()); }

    static final Set<String> NOISE = Set.of("uk", "ac", "manchester", "tornado", "api", "types");

    /** Per task-graph execution: a summary row, then one row per task with its operations. */
    public List<Map<String, Object>> taskSummary() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (TaskGraph g : taskGraphs) {
            long allocs = 0, deallocs = 0, persisted = 0, allocated = 0, transferred = 0;
            for (Operation op : g.operations) {
                if (op.operation.equals("ALLOC")) { allocs++; allocated += op.size; }
                if (op.operation.equals("DEALLOC")) { deallocs++; if (op.status.contains("Persisted")) persisted++; }
                if (op.operation.startsWith("TRANSFER")) transferred += op.size;
            }
            List<String> depDetails = new ArrayList<>();
            for (List<String> hashes : g.dependencies.values()) {
                List<String> objs = new ArrayList<>();
                for (String h : hashes) {
                    MemoryObject obj = memoryObjects.get(h);
                    if (obj == null) continue;
                    String t = obj.objectType;
                    String typeName;
                    if (t.contains(":")) typeName = t.split(":", -1)[0];
                    else if (t.contains(".")) {
                        List<String> parts = new ArrayList<>();
                        for (String p : t.split("\\.", -1)) if (!NOISE.contains(p)) parts.add(p);
                        typeName = parts.isEmpty() ? t : parts.get(parts.size() - 1);
                    } else typeName = t;
                    objs.add(typeName + "@" + h);
                }
                if (!objs.isEmpty()) depDetails.add(String.join(", ", objs));
            }
            Map<String, List<Operation>> taskOps = new LinkedHashMap<>();
            List<String> order = new ArrayList<>();
            String current = null;
            for (Operation op : g.operations) {
                if (op.operation.equals("LAUNCH") && !op.taskName.isEmpty()) {
                    current = op.taskName;
                    if (!order.contains(current)) order.add(current);
                }
                taskOps.computeIfAbsent(current != null ? current : g.graphId + "_setup", k -> new ArrayList<>()).add(op);
            }
            if (taskOps.isEmpty()) {
                taskOps.put(g.graphId + "_main", g.operations);
                order = new ArrayList<>(List.of(g.graphId + "_main"));
            } else if (taskOps.containsKey(g.graphId + "_setup")) {
                order.add(0, g.graphId + "_setup");
            }
            rows.add(row(g.graphId, "📊 " + g.graphId + " (Total Operations: " + g.operations.size() + ")", g.device, allocs, deallocs, persisted,
                    mb(allocated), mb(transferred), depDetails.isEmpty() ? "None" : String.join("\n", depDetails), g.operations.size()));
            for (String task : order) {
                List<Operation> ops = taskOps.getOrDefault(task, List.of());
                Map<String, Integer> counts = new LinkedHashMap<>();
                long a = 0, dl = 0, ps = 0, al = 0, tr = 0;
                for (Operation op : ops) {
                    counts.merge(op.operation, 1, Integer::sum);
                    if (op.operation.equals("ALLOC")) { a++; al += op.size; }
                    if (op.operation.equals("DEALLOC")) { dl++; if (op.status.contains("Persisted")) ps++; }
                    if (op.operation.startsWith("TRANSFER")) tr += op.size;
                }
                List<String> summary = new ArrayList<>();
                counts.forEach((k, v) -> summary.add(k + ": " + v));
                rows.add(row(g.graphId, "↳ " + task + " (" + ops.size() + " ops)", g.device, a, dl, ps, mb(al), mb(tr), String.join(", ", summary), ops.size()));
            }
        }
        if (rows.isEmpty()) rows.add(row("No Data", "No Tasks Found", "N/A", 0, 0, 0, "0.00", "0.00", "None", 0));
        return rows;
    }

    static Map<String, Object> row(String graph, String task, String device, long allocs, long deallocs, long persisted, String allocated,
                                   String transferred, String deps, long ops) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("TaskGraph", graph);
        r.put("Task", task);
        r.put("Device", device);
        r.put("Allocations", allocs);
        r.put("Deallocations", deallocs);
        r.put("PersistedObjects", persisted);
        r.put("TotalMemoryAllocated (MB)", allocated);
        r.put("TotalMemoryTransferred (MB)", transferred);
        r.put("Dependencies", deps);
        r.put("NumOperations", ops);
        return r;
    }

    /** Objects copied host-to-device in more than one execution of the same task graph (ALWAYS transfers only). */
    public List<Map<String, Object>> repeatedTransfers(int top) {
        Map<String, Map<String, Object>> counts = new LinkedHashMap<>();
        for (TaskGraph g : taskGraphs) {
            for (Operation op : g.operations) {
                if (!op.operation.equals("TRANSFER_HOST_TO_DEVICE_ALWAYS")) continue;
                for (String obj : op.objects) {
                    Map<String, Object> e = counts.computeIfAbsent(g.graphId + "\u0000" + obj, k -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("graph", g.graphId);
                        m.put("object", obj);
                        m.put("transfers", 0L);
                        m.put("bytes", 0L);
                        m.put("mode", op.operation);
                        return m;
                    });
                    e.put("transfers", (long) e.get("transfers") + 1);
                    e.put("bytes", (long) e.get("bytes") + op.size);
                }
            }
        }
        List<Map<String, Object>> repeated = new ArrayList<>(counts.values().stream().filter(e -> (long) e.get("transfers") > 1).toList());
        repeated.sort((x, y) -> {
            int c = Long.compare((long) y.get("bytes"), (long) x.get("bytes"));
            return c != 0 ? c : Long.compare((long) y.get("transfers"), (long) x.get("transfers"));
        });
        return repeated.subList(0, Math.min(top, repeated.size()));
    }

    public List<String> devices() {
        java.util.TreeSet<String> out = new java.util.TreeSet<>();
        taskGraphs.forEach(g -> out.add(g.device));
        return new ArrayList<>(out);
    }

    /** Every task name, sorted (the bytecode summary of a session). */
    public List<String> allTasks() {
        java.util.TreeSet<String> out = new java.util.TreeSet<>();
        taskGraphs.forEach(g -> out.addAll(g.tasks));
        return new ArrayList<>(out);
    }

    /** What to do with a log in the table layout that TornadoVM prints by default from 8.3.1. */
    public static final String TABLE_HINT = "This bytecode log is in the table layout of TornadoVM 8.3.1 and later, which TornadoViz cannot read. "
            + "Run again with --printBytecodes=legacy.";
    static final Pattern TABLE = Pattern.compile("TornadoVM bytecodes \\u00b7 plan ");

    /** A log in the table layout (and none in the one TornadoViz reads). */
    public static boolean isTable(String text) {
        return TABLE.matcher(ANSI.matcher(text).replaceAll("")).find() && !hasBytecodes(text);
    }

    static final Pattern HEADER = Pattern.compile("(?i)running\\s+bytecodes\\s+for");

    public static boolean hasBytecodes(String text) { return HEADER.matcher(ANSI.matcher(text).replaceAll("")).find(); }
}
