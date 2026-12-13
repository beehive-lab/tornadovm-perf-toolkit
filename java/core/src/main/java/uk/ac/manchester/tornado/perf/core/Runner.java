// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs sessions in background threads, one handle per running session.
 * A run is split into passes (launches): pass 1 has the TornadoVM sources and JVM agents; each
 * vendor profiler that launches the application gets its own pass.
 */
public final class Runner {
    /** A running session: its process, recent output, and the run in progress of a group. */
    public static final class Handle {
        public final String sessionId;
        volatile Process process;
        volatile boolean cancelled;
        /** Trace: stop the application cleanly and collect. */
        volatile boolean stopRequested;
        volatile Handle child;
        volatile Thread thread;
        private final List<String> log = Collections.synchronizedList(new ArrayList<>());

        Handle(String id) { this.sessionId = id; }

        void log(String line) {
            synchronized (log) {
                log.add(line);
                if (log.size() > 500) log.subList(0, log.size() - 500).clear();
            }
        }

        public List<String> tail(int n) {
            synchronized (log) { return new ArrayList<>(log.subList(Math.max(0, log.size() - n), log.size())); }
        }

        public Handle child() { return child; }

        public void cancel() {
            cancelled = true;
            Handle c = child;
            if (c != null) c.cancel();
            Process p = process;
            if (p != null && p.isAlive()) stopTree(p, 10);
        }
    }

    /**
     * Stop a process and its children: a polite stop (SIGTERM: JFR and TornadoVM write their files), then a kill.
     * Through its ProcessHandle: Process.destroy() also closes our end of its output, so what the
     * application prints while it shuts down would be lost.
     */
    public static void stopTree(Process p, long waitS) {
        List<ProcessHandle> kids = p.descendants().toList();
        p.toHandle().destroy();
        kids.forEach(ProcessHandle::destroy);
        try {
            if (!p.waitFor(waitS, TimeUnit.SECONDS)) {
                kids.forEach(ProcessHandle::destroyForcibly);
                p.toHandle().destroyForcibly();
                p.waitFor(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.toHandle().destroyForcibly();
        }
    }

    public volatile SessionStore store;
    public final Map<String, Handle> handles = new ConcurrentHashMap<>();
    /** Every runner of this process, for {@link #cancelAll} when the process is ending. */
    private static final Set<Runner> ALL = Collections.newSetFromMap(Collections.synchronizedMap(new java.util.WeakHashMap<>()));

    public Runner(SessionStore store) {
        this.store = store;
        Adapters.init();
        ALL.add(this);
    }

    /**
     * Cancel every running session of every runner in this process (it is ending) and wait until they are saved as
     * cancelled (a runner drops a handle right after saving). Returns the number of sessions cancelled.
     */
    public static int cancelAll(long timeoutMs) {
        List<Runner> runners;
        synchronized (ALL) { runners = new ArrayList<>(ALL); }
        List<Handle> hs = new ArrayList<>();
        for (Runner r : runners) hs.addAll(r.handles.values());
        hs.forEach(Handle::cancel);
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline
                && hs.stream().anyMatch(h -> runners.stream().anyMatch(r -> r.handles.containsKey(h.sessionId)))) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                break;
            }
        }
        return (int) hs.stream().map(h -> h.sessionId).distinct().count();
    }

    /** Adaptive repetitions stop when the mean wall time is known within 1% (standard error). */
    public static final double TARGET_SEM = 0.01;

    /** Is the mean of these wall times known within {@link #TARGET_SEM} (standard error / mean)? */
    public static boolean precise(List<Double> times) {
        if (times.size() < 2) return false;
        double mean = times.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double var = times.stream().mapToDouble(t -> (t - mean) * (t - mean)).sum() / (times.size() - 1);
        return mean > 0 && Math.sqrt(var / times.size()) / mean <= TARGET_SEM;
    }

    /** Is any session of this process running? */
    public static boolean anyRunning() {
        synchronized (ALL) { return ALL.stream().anyMatch(r -> !r.handles.isEmpty()); }
    }

    /**
     * Wait until nobody else measures on this machine (see {@link MeasureLock}), then take the measurement lock and
     * note the machine's load. Returns the lock, or null if cancelled while waiting (the session is then saved as
     * cancelled and its handle dropped).
     */
    MeasureLock acquireMeasurement(Session s, Handle h) {
        return acquireMeasurement(s, h, null);
    }

    /** {@code devices}: with per-device locks, the devices a recording of an app may use (all of the machine's). */
    MeasureLock acquireMeasurement(Session s, Handle h, List<String> devices) {
        MeasureLock lock = new MeasureLock(store.root(), s.target() == null ? "" : s.target().path("key").asText(""), devices);
        boolean ok = lock.acquire(s.id(), true, holder -> {
            String who = holder.path("session").asText("");
            String where = holder.has("pid") ? " (process " + holder.get("pid").asText() + ")" : "";
            s.status(Session.PENDING).message("Waiting for " + (who.isEmpty() ? "another measurement" : who) + where
                    + " to finish: one measurement at a time on this machine.");
            h.log("[tornado-perf] " + s.message());
            save(s);
        }, () -> h.cancelled);
        if (!ok) {
            s.status(Session.CANCELLED).message("Cancelled while waiting for another measurement.");
            save(s);
            handles.remove(s.id());
            return null;
        }
        if (s.message().startsWith("Waiting for ")) s.message("");
        ObjectNode load = MeasureLock.machineLoad();
        if (load != null) {
            JsonNode env = s.json().get("environment");
            ObjectNode e = env instanceof ObjectNode o ? o : s.json().putObject("environment");
            e.set("load", load);
        }
        if (!lock.device.isEmpty()) environment(s).put("lock", "device");
        noteConcurrent(s, lock);
        noteGpu(s, "before");
        return lock;
    }

    /**
     * NVIDIA targets: the GPU's state (clock, power, temperature, throttle counters) just before and after the launches, and
     * samples in between: how long it was held back while busy ({@code throttled_s}; see GpuState).
     */
    static void noteGpu(Session s, String when) {
        if (!GpuState.isNvidia(s.target())) return;
        ObjectNode env = environment(s);
        if (when.equals("after") && !env.has("gpu")) return;
        GpuState.Sampler sampler = when.equals("after") ? GPU_SAMPLERS.remove(s.id()) : null;
        ObjectNode sampled = sampler == null ? null : sampler.stop();
        com.fasterxml.jackson.databind.node.ArrayNode state = GpuState.nvidiaState();
        if (state == null || state.isEmpty()) return;
        ObjectNode gpu = env.has("gpu") && env.get("gpu").isObject() ? (ObjectNode) env.get("gpu") : env.putObject("gpu");
        gpu.set(when, state);
        if (when.equals("before")) {
            GpuState.Sampler started = GpuState.startSampler();
            if (started != null) GPU_SAMPLERS.put(s.id(), started);
        } else {
            gpu.set("counters_s", GpuState.throttled(gpu.path("before"), state)); // recorded, not used (see GpuState)
            if (sampled != null) gpu.set("sampled", sampled);
            gpu.set("throttled_s", sampled != null ? sampled.get("held_back_s").deepCopy() : Json.object());
        }
    }

    /** Session id -> the GPU sampler while it runs. */
    static final Map<String, GpuState.Sampler> GPU_SAMPLERS = new ConcurrentHashMap<>();

    static ObjectNode environment(Session s) {
        JsonNode env = s.json().get("environment");
        return env instanceof ObjectNode o ? o : s.json().putObject("environment");
    }

    /**
     * With per-device locks: record the measurements on other devices that overlap this one (at its start and its end), for
     * diff to say the numbers may be disturbed.
     */
    static void noteConcurrent(Session s, MeasureLock lock) {
        List<ObjectNode> others = lock.others(s.id());
        if (others.isEmpty()) return;
        ObjectNode env = environment(s);
        com.fasterxml.jackson.databind.node.ArrayNode seen = env.has("concurrent") && env.get("concurrent").isArray()
                ? (com.fasterxml.jackson.databind.node.ArrayNode) env.get("concurrent") : env.putArray("concurrent");
        for (ObjectNode o : others) {
            boolean known = false;
            for (JsonNode k : seen) {
                if (k.path("device").asText().equals(o.get("device").asText()) && k.path("session").asText().equals(o.get("session").asText())) known = true;
            }
            if (!known) seen.add(o);
        }
    }

    record Pass(List<String> tools, String wrapper) {}

    static List<Pass> planPasses(List<String> tools, boolean combine) {
        List<String> inline = new ArrayList<>(), wrappers = new ArrayList<>();
        for (String t : tools) (Adapters.ALL.containsKey(t) && Adapters.ALL.get(t).wraps() ? wrappers : inline).add(t);
        if (combine) {
            if (wrappers.size() > 1) throw new IllegalArgumentException("Only one vendor profiler can wrap a single launch; disable 'combine' or pick one.");
            List<String> all = new ArrayList<>(inline);
            all.addAll(wrappers);
            return List.of(new Pass(all, wrappers.isEmpty() ? "" : wrappers.get(0)));
        }
        List<Pass> passes = new ArrayList<>();
        if (!inline.isEmpty() || wrappers.isEmpty()) passes.add(new Pass(inline, ""));
        wrappers.forEach(w -> passes.add(new Pass(List.of(w), w)));
        return passes;
    }

    /** Problems that prevent running these tools on this target (empty: fine). */
    static List<String> checkTools(Environment env, Target target, List<String> tools) {
        List<String> problems = new ArrayList<>();
        for (String tool : tools) {
            Adapters.Adapter a = Adapters.ALL.get(tool);
            if (a == null) {
                problems.add(Tools.names().getOrDefault(tool, tool) + " is not a tool the toolkit can run.");
                continue;
            }
            Tools.Status s = env.tools.get(tool);
            if (s == null || !s.installed) problems.add(a.name() + " is not installed.");
            Compat.Support sup = Compat.evaluate(tool, target, env.hardware.os(), env.hardware.cpuVendor());
            if (sup.status().equals("unsupported")) problems.add(a.name() + " cannot profile " + target.label() + ": " + sup.reason());
        }
        if (!target.backend.equals("java") && !env.tornado.found) problems.add("TornadoVM is not installed.");
        return problems;
    }

    public static List<String> usableTools(Environment env, List<String> tools, Target target) {
        return tools.stream().filter(t -> Adapters.ALL.containsKey(t) && env.tools.get(t) != null && env.tools.get(t).installed
                && !Compat.evaluate(t, target, env.hardware.os(), env.hardware.cpuVendor()).status().equals("unsupported")).toList();
    }

    static List<String> args(RunConfig c, Target t, boolean baseline) {
        List<String> a = new ArrayList<>();
        c.appArgs.forEach(x -> a.add(x.replace("{device}", t.deviceId)));
        if (baseline) a.addAll(c.baselineArgs);
        return a;
    }

    /** The application's command line for one pass (without a wrapping vendor tool). */
    static List<String> buildCommand(RunConfig c, Target target, List<String> launcher, List<String> tornadoFlags,
                                     List<String> jvmOptions, String java, List<String> tornadoJavaFlags, String jmhResult) {
        boolean baseline = target.backend.equals("java");
        List<String> jvm = new ArrayList<>(c.jvmOptions);
        jvm.addAll(jvmOptions);
        if (!baseline) c.deviceTasks.forEach(task -> jvm.add("-D" + task + ".device=" + target.deviceId));
        List<String> flags = baseline ? List.of() : tornadoFlags;  // the baseline runs without TornadoVM instrumentation
        List<String> args = args(c, target, baseline);
        if (c.mode.equals("command")) {
            String text = c.command.replace("{tornado_flags}", Shell.join(flags)).replace("{jvm_options}", Shell.join(jvm))
                    .replace("{device}", target.deviceId).replace("{args}", Shell.join(args));
            return Shell.split(text);
        }
        if (c.launcher.equals("plain")) {
            if (!baseline) throw new IllegalArgumentException("Plain java runs without TornadoVM: choose the plain-Java target.");
            return Launch.buildJavaCommand(c, java, List.of(), jvm, List.of(), args, jmhResult);
        }
        if (c.launcher.equals("java") || c.mode.equals("jmh")) {
            return Launch.buildJavaCommand(c, java, tornadoJavaFlags == null ? List.of() : tornadoJavaFlags, jvm, flags, args, jmhResult);
        }
        if (launcher.isEmpty()) throw new IllegalArgumentException("TornadoVM launcher not found.");
        List<String> cmd = new ArrayList<>(launcher);
        cmd.addAll(flags);
        if (!jvm.isEmpty()) cmd.add("--jvm=" + String.join(" ", jvm));  // "--jvm VALUE" is read as a missing value
        switch (c.mode) {
            case "jar" -> cmd.addAll(List.of("-jar", c.jar));
            case "module" -> cmd.addAll(List.of("-m", c.module));
            default -> {
                if (!c.classpath.isEmpty()) cmd.addAll(List.of("-cp", c.classpath));
                cmd.add(c.mainClass);
            }
        }
        if (!args.isEmpty()) {
            if (c.argsStyle.equals("params")) cmd.add("--params=" + String.join(" ", args));
            else cmd.addAll(args);
        }
        return cmd;
    }

    /** The tornado launcher splits its arguments at spaces: then java + TornadoVM's flags is used instead. */
    static boolean needsPlainJava(RunConfig c, Target t, List<String> flags, List<String> jvm) {
        if (c.launcher.equals("java") || c.launcher.equals("plain") || c.mode.equals("jmh") || c.mode.equals("command")) return false;
        List<String> parts = new ArrayList<>(List.of(c.classpath, c.jar, c.module, c.mainClass));
        parts.addAll(c.jvmOptions);
        parts.addAll(jvm);
        parts.addAll(flags);
        parts.addAll(args(c, t, t.backend.equals("java")));
        return parts.stream().anyMatch(p -> p != null && p.chars().anyMatch(Character::isWhitespace));
    }

    static ObjectNode snapshot(Environment env, List<String> tools) {
        ObjectNode o = Json.object();
        o.put("os", env.hardware.os()).put("os_release", env.hardware.osRelease()).put("cpu", env.hardware.cpuModel())
                .put("tornado_version", env.tornado.version).put("tornado_sdk", env.tornado.sdk)
                .put("jdk", (env.jdk.vendor() + " " + env.jdk.version()).strip());
        ObjectNode t = o.putObject("tools");
        tools.forEach(x -> { if (env.tools.containsKey(x)) t.put(x, env.tools.get(x).version); });
        return o;
    }

    Session newSession(String name, String kind, String status, RunConfig c, Environment env, List<String> tools) throws IOException {
        Session s = store.create(name, kind, status);
        s.json().set("tools", Json.toArray(tools));
        s.json().set("config", c.toJson());
        s.json().set("environment", snapshot(env, tools));
        s.json().put("project", c.project);
        store.save(s);
        return s;
    }

    public Session start(Environment env, RunConfig config, Target target, List<String> toolsIn, boolean wait) throws IOException {
        List<String> tools = new ArrayList<>(toolsIn);
        if (config.mode.equals("jmh") && !tools.contains("jmh")) tools.add("jmh");
        RunConfig launch = Launch.prepareJavaFile(config, env);  // a .java/.class file -> classpath + main class
        List<String> problems = new ArrayList<>(Launch.checkMainClass(launch));
        problems.addAll(checkTools(env, target, tools));
        if (!problems.isEmpty()) throw new IllegalArgumentException(String.join("\n", problems));
        List<Pass> passes = planPasses(tools, config.combinePasses);
        Session s = newSession(config.name + " · " + target.label(), "run", Session.PENDING, config, env, tools);  // as given: re-run recompiles
        s.json().set("target", target.toJson());
        store.save(s);
        Handle h = new Handle(s.id());
        handles.put(s.id(), h);
        h.thread = new Thread(() -> run(h, s, env, launch, target, passes), "run-" + s.id());
        h.thread.setDaemon(true);
        h.thread.start();
        if (wait) {
            join(h);
            return store.get(s.id());
        }
        return s;
    }

    /** Wait until the session started here has finished; returns it as saved. */
    public Session waitFor(String sessionId) throws IOException {
        Handle h = handles.get(sessionId);
        if (h != null) join(h);
        return store.get(sessionId);
    }

    static void join(Handle h) {
        try {
            h.thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The same application on several targets, one after the other (the plain-Java baseline gets JVM tools only). */
    public Session startComparison(Environment env, RunConfig config, List<Target> targets, List<String> tools, boolean wait) throws IOException {
        List<Object[]> plan = new ArrayList<>();
        for (Target t : targets) {
            List<String> usable = new ArrayList<>(usableTools(env, tools, t));
            Tools.Status prof = env.tools.get("tornado-profiler");
            if (!usable.contains("tornado-profiler") && !t.backend.equals("java") && prof != null && prof.installed) usable.add(0, "tornado-profiler");
            plan.add(new Object[]{config, t, usable});
        }
        Session parent = newSession(config.name + " · comparison", "comparison", Session.RUNNING, config, env, tools);
        return runGroup(env, parent, plan, wait);
    }

    Session runGroup(Environment env, Session parent, List<Object[]> plan, boolean wait) throws IOException {
        Handle h = new Handle(parent.id());
        handles.put(parent.id(), h);
        h.thread = new Thread(() -> {
            List<String> children = new ArrayList<>();
            StringBuilder message = new StringBuilder();
            try {
                for (Object[] item : plan) {
                    if (h.cancelled) break;
                    Session child;
                    try {
                        @SuppressWarnings("unchecked") List<String> tools = (List<String>) item[2];
                        child = start(env, (RunConfig) item[0], (Target) item[1], tools, false);
                    } catch (IllegalArgumentException e) {
                        message.append(((Target) item[1]).label()).append(": ").append(e.getMessage()).append('\n');
                        continue;
                    }
                    Handle ch = handles.get(child.id());
                    if (ch != null) {
                        h.child = ch;
                        join(ch);
                        h.child = null;
                    }
                    Session done = store.get(child.id());
                    done.json().put("parent", parent.id());
                    store.save(done);
                    children.add(child.id());
                    parent.children(new ArrayList<>(children));
                    parent.message(message.toString());
                    store.save(parent);
                }
                // nothing ran (every item failed to start): the group failed, with the reasons
                parent.status(h.cancelled ? Session.CANCELLED : children.isEmpty() ? Session.FAILED : Session.COMPLETED);
            } catch (Exception e) {
                parent.status(Session.FAILED);
                message.append(e.getMessage());
            } finally {
                parent.children(children).message(message.toString().strip());
                try {
                    store.save(parent);
                } catch (IOException ignored) {
                    Log.swallowed(ignored);
                    // the folder was removed
                }
                handles.remove(parent.id());
            }
        }, "group-" + parent.id());
        h.thread.setDaemon(true);
        h.thread.start();
        if (wait) {
            join(h);
            return store.get(parent.id());
        }
        return parent;
    }

    // -- re-run -----------------------------------------------------------------------------------

    static final Set<String> INJECTING_ENV = Set.of("LD_PRELOAD", "LD_LIBRARY_PATH", "LD_AUDIT", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS",
            "JDK_JAVA_OPTIONS", "CLASSPATH", "PYTHONPATH", "PYTHONSTARTUP", "BASH_ENV", "ENV", "PATH");
    static final List<String> RUN_FIELDS = List.of("mode", "launcher", "command", "shell", "workload", "ready", "java_file", "jar",
            "classpath", "main_class", "module", "app_args", "jvm_options", "baseline_args", "working_dir", "env", "jmh_args");

    /** Re-running a session recorded elsewhere needs the user's confirmation; this is what to show. */
    public static final class UntrustedRerun extends IllegalArgumentException {
        public final ObjectNode preview;

        UntrustedRerun(ObjectNode preview) {
            super(preview.get("session").asText() + " was recorded elsewhere (" + preview.get("origin").asText() + "). Its command:\n"
                    + preview.get("text").asText() + "\nRe-run it only if you trust it (CLI: --trust).");
            this.preview = preview;
        }
    }

    static boolean injecting(String key) {
        String k = key.toUpperCase();
        return INJECTING_ENV.contains(k) || k.startsWith("DYLD_");
    }

    public static ObjectNode rerunPreview(Session s) {
        ObjectNode shown = Json.object();
        StringBuilder text = new StringBuilder();
        for (String f : RUN_FIELDS) {
            JsonNode v = s.config().get(f);
            if (v == null || v.isNull() || (v.isTextual() && v.asText().isEmpty()) || (v.isContainerNode() && v.isEmpty())) continue;
            shown.set(f, v);
            String value = v.isArray() ? String.join(" ", Json.strings(v)) : v.isTextual() ? v.asText() : v.toString();
            text.append("  ").append(f).append(": ").append(value).append('\n');
        }
        List<String> dropped = new ArrayList<>();
        s.config().path("env").fieldNames().forEachRemaining(k -> { if (injecting(k)) dropped.add(k); });
        if (!dropped.isEmpty()) text.append("  (not passed on: ").append(String.join(", ", dropped.stream().sorted().toList())).append(")\n");
        ObjectNode o = Json.object();
        o.put("session", s.id()).put("origin", s.origin());
        o.set("config", shown);
        o.put("text", text.length() == 0 ? "  (none)" : text.toString().stripTrailing());
        return o;
    }

    public Session rerun(Environment env, String sessionId, JsonNode overrides, boolean trusted) throws IOException {
        Session old = store.get(sessionId);
        if (!old.origin().isEmpty() && !trusted) throw new UntrustedRerun(rerunPreview(old));
        ObjectNode cfg = old.config().deepCopy();
        if (overrides != null && overrides.isObject()) cfg.setAll((ObjectNode) overrides);
        if (!old.origin().isEmpty() && cfg.path("env").isObject()) {
            ObjectNode clean = Json.object();
            cfg.get("env").fields().forEachRemaining(e -> { if (!injecting(e.getKey())) clean.set(e.getKey(), e.getValue()); });
            cfg.set("env", clean);
        }
        RunConfig config = RunConfig.fromJson(cfg);
        switch (old.kind()) {
            case "trace" -> {
                if (old.config().has("collect") && !old.config().has("command")) {
                    throw new IllegalArgumentException("This trace was collected from an application started elsewhere; "
                            + "start it again with the same settings and collect.");
                }
                return Trace.start(this, env, Trace.Config.fromJson(cfg), false);
            }
            case "sweep" -> {
                List<String> keys = new ArrayList<>(new java.util.LinkedHashSet<>(store.validIds(old.children()).stream().map(c -> {
                    try {
                        return Json.text(store.get(c).target(), "key");
                    } catch (IOException e) {
                        return "";
                    }
                }).toList()));
                List<Target> targets = new ArrayList<>();
                for (String k : keys) targets.add(env.target(k));
                if (targets.isEmpty() || targets.contains(null)) throw new IllegalArgumentException("Some devices of the original sweep are no longer available.");
                return Sweeps.start(this, env, config, targets, old.tools(), Sweeps.Spec.fromJson(old.config().path("sweep")), false);
            }
            case "comparison" -> {
                List<Target> targets = new ArrayList<>();
                for (String c : store.validIds(old.children())) {
                    Target t = env.target(Json.text(store.get(c).target(), "key"));
                    if (t == null) throw new IllegalArgumentException("Some devices of the original comparison are no longer available.");
                    targets.add(t);
                }
                if (targets.isEmpty()) throw new IllegalArgumentException("Some devices of the original comparison are no longer available.");
                return startComparison(env, config, targets, old.tools(), false);
            }
            default -> {
                Target t = env.target(Json.text(old.target(), "key"));
                if (t == null) throw new IllegalArgumentException("Device " + Json.text(old.target(), "label") + " is not available on this machine.");
                return start(env, config, t, old.tools(), false);
            }
        }
    }

    public void cancel(String sessionId) {
        Handle h = handles.get(sessionId);
        if (h != null) h.cancel();
    }

    // -- one run ----------------------------------------------------------------------------------

    /** TornadoVM appends to these after every task-graph execution: with repetitions, each launch keeps its own. */
    static final List<String> APPENDED = List.of("profile.json", "bytecodes.log", "kernels.txt");

    static void setAside(Path runDir, int launch) throws IOException {
        for (String name : APPENDED) {
            Path p = runDir.resolve(name);
            if (Files.isRegularFile(p)) {
                int dot = name.lastIndexOf('.');
                Files.move(p, runDir.resolve(name.substring(0, dot) + ".launch-" + launch + name.substring(dot)),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /** A path to the session folder without whitespace, for the output paths given to TornadoVM (it splits at spaces). */
    static Path[] spaceless(Path folder) {
        if (folder.toString().chars().noneMatch(Character::isWhitespace)) return new Path[]{folder, null};
        Path tmp = null;
        try {
            tmp = Files.createTempDirectory("tornado-perf-");
            Path link = Files.createSymbolicLink(tmp.resolve("session"), folder);
            if (link.toString().chars().anyMatch(Character::isWhitespace)) throw new IOException("temporary folder has spaces");
            return new Path[]{link, tmp};
        } catch (IOException | UnsupportedOperationException e) {  // no symlinks (e.g. Windows without the privilege)
            if (tmp != null) {
                try {
                    SessionStore.deleteTree(tmp);
                } catch (IOException ignored) {
                    Log.swallowed(ignored);
                    // temporary folder
                }
            }
            return new Path[]{folder, null};
        }
    }

    void run(Handle h, Session s, Environment env, RunConfig config, Target target, List<Pass> passes) {
        MeasureLock lock = acquireMeasurement(s, h);
        if (lock == null) return;
        s.status(Session.RUNNING);
        save(s);
        Path[] alias = spaceless(store.path(s.id()));
        Path base = alias[0];
        try {
            int index = 0;
            for (Pass pass : passes) {
                index++;
                if (h.cancelled) break;
                Path runDir = base.resolve("pass-" + index);
                Files.createDirectories(runDir);
                Adapters.Context ctx = new Adapters.Context(base, runDir, target, env.hardware.os(), env.tools, env.jdk.home(),
                        env.jdk.jfr(), config.toolOptions);
                List<Adapters.Adapter> adapters = pass.tools().stream().map(Adapters.ALL::get).toList();
                List<String> flags = new ArrayList<>(), jvm = new ArrayList<>();
                Map<String, String> extraEnv = new LinkedHashMap<>();
                for (Adapters.Adapter a : adapters) {
                    flags.addAll(a.tornadoFlags(ctx));
                    jvm.addAll(a.jvmOptions(ctx));
                    extraEnv.putAll(a.env(ctx));
                }
                extraEnv.putAll(config.env);
                RunConfig passConfig = config;
                if (needsPlainJava(config, target, flags, jvm) && !env.jdk.java().isEmpty()) {
                    passConfig = config.copy();
                    passConfig.launcher = "java";
                    h.log("[tornado-perf] A path contains spaces: starting with java and TornadoVM's flags instead of the tornado launcher.");
                }
                List<String> javaFlags = null;
                if (!passConfig.launcher.equals("plain") && (passConfig.launcher.equals("java") || passConfig.mode.equals("jmh"))) {
                    javaFlags = Launch.javaFlags(env.tornado.launcher, env.tornado.sdk, env.jdk.home());
                }
                List<String> command = buildCommand(passConfig, target, env.tornado.launcher, flags, jvm, env.jdk.java(), javaFlags,
                        runDir.resolve("jmh.json").toString());
                if (!pass.wrapper().isEmpty()) command = Adapters.ALL.get(pass.wrapper()).wrap(ctx, command);
                ObjectNode record = s.passes().addObject();
                record.put("index", index);
                record.set("tools", Json.toArray(pass.tools()));
                record.set("command", Json.toArray(command));
                record.putNull("exit_code");
                record.putNull("wall_time_s");
                record.put("dir", "pass-" + index);
                save(s);
                // the first pass is the reference: warm-up launches, then the measured repetitions
                int warmup = index == 1 ? Math.max(0, config.warmupRuns) : 0, measured = index == 1 ? Math.max(1, config.repetitions) : 1;
                // adaptive: more measured launches, up to maxRepetitions, until the mean is precise enough
                int most = index == 1 ? Math.max(measured, config.maxRepetitions) : measured;
                String shown = most == measured ? String.valueOf(warmup + measured) : (warmup + measured) + "-" + (warmup + most);
                List<Double> times = new ArrayList<>();
                int code = 0;
                String stopped = "";
                for (int launch = 0; launch < warmup + most; launch++) {
                    if (h.cancelled) break;
                    if (launch >= warmup + measured && precise(times)) {
                        stopped = "precise";
                        break;
                    }
                    if (warmup + most > 1) h.log("--- launch " + (launch + 1) + "/" + shown + (launch < warmup ? " (warm-up)" : "") + " ---");
                    if (launch > 0) setAside(runDir, launch);
                    double[] result = launch(h, command, runDir, config, env, extraEnv);
                    code = (int) result[0];
                    if (code != 0) break;
                    if (launch >= warmup) times.add(result[1]);
                }
                record.put("exit_code", code);
                if (times.isEmpty()) record.putNull("wall_time_s"); else record.put("wall_time_s", times.get(0));
                ArrayNode wt = record.putArray("wall_times");
                times.forEach(wt::add);
                record.put("warmup_runs", warmup);
                if (most > measured) {
                    ObjectNode adaptive = record.putObject("adaptive");
                    adaptive.put("max_repetitions", most).put("target_sem", TARGET_SEM)
                            .put("stopped", !stopped.isEmpty() ? stopped : times.size() >= most ? "limit" : "");
                }
                for (Adapters.Adapter a : adapters) a.collect(ctx).forEach(art -> s.artifacts().add(art));
                s.artifacts().add(Adapters.artifact("app", "log", ctx.rel(runDir.resolve("stdout.log")), "Pass " + index + " output"));
                save(s);
                if (code != 0 && !h.cancelled) s.message("Pass " + index + " exited with code " + code + "." + outputHint(runDir.resolve("stdout.log")));
            }
            store.resummarize(s);
            boolean failed = false;
            for (JsonNode p : s.passes()) if (p.path("exit_code").asInt(-1) != 0) failed = true;
            s.status(h.cancelled ? Session.CANCELLED : failed ? Session.FAILED : Session.COMPLETED);
        } catch (Exception e) {  // report, never crash the UI
            s.status(Session.FAILED).message(e.getMessage() == null ? e.toString() : e.getMessage());
        } finally {
            noteConcurrent(s, lock);
            noteGpu(s, "after");
            lock.release();
            if (alias[1] != null) {
                try {  // the link and its temporary folder only; the session itself stays
                    Files.deleteIfExists(alias[1].resolve("session"));
                    Files.deleteIfExists(alias[1]);
                } catch (IOException ignored) {
                    Log.swallowed(ignored);
                    // temporary folder
                }
            }
            save(s);
            handles.remove(s.id());
        }
    }

    /** One launch: output to stdout.log and the live log; returns {exit code, wall seconds}. */
    double[] launch(Handle h, List<String> command, Path runDir, RunConfig config, Environment env, Map<String, String> extraEnv) throws IOException {
        Map<String, String> procEnv = Probes.launcherEnv(System.getenv(), env.tornado.sdk, env.jdk.home()); // the JDK the session records
        procEnv.putAll(extraEnv);
        Files.writeString(runDir.resolve("command.txt"), Shell.join(command) + "\n");
        ProcessBuilder pb = new ProcessBuilder(command).redirectErrorStream(true);
        pb.environment().clear();
        pb.environment().putAll(procEnv);
        if (!config.workingDir.isEmpty()) pb.directory(Path.of(Launch.expand(config.workingDir)).toFile());
        long start = System.nanoTime();
        try (Writer out = Files.newBufferedWriter(runDir.resolve("stdout.log"), StandardCharsets.UTF_8)) {
            Process p;
            try {
                p = pb.start();
            } catch (IOException e) {
                out.write("Failed to start: " + e.getMessage() + "\n");
                h.log("Failed to start: " + e.getMessage());
                return new double[]{-1, 0};
            }
            p.getOutputStream().close();
            h.process = p;
            Thread timer = new Thread(() -> {
                try {
                    if (!p.waitFor((long) (config.timeoutS * 1000), TimeUnit.MILLISECONDS)) h.cancel();
                } catch (InterruptedException ignored) {
                    Log.swallowed(ignored);
                    // the launch ended
                }
            }, "timeout");
            timer.setDaemon(true);
            timer.start();
            try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    out.write(line);
                    out.write('\n');
                    h.log(line);
                }
            }
            int code;
            try {
                code = p.waitFor();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                code = -1;
            }
            timer.interrupt();
            return new double[]{code, (System.nanoTime() - start) / 1e9};
        }
    }

    void save(Session s) {
        try {
            store.save(s);
        } catch (IOException ignored) {
            Log.swallowed(ignored);
            // the session folder was removed meanwhile
        }
    }

    static final String[][] HINTS = {
            {"error: unrecognized arguments", "The tornado launcher read the program's arguments as its own options: pass "
                    + "them with --params (the default; leave out --positional)."},
            {"Could not find or load main class", "Java cannot find the main class: check the classpath (was the code compiled?)."},
            {"ClassNotFoundException", "A class is missing from the classpath."},
            {"NoClassDefFoundError", "A class is missing at run time: check the classpath and the TornadoVM jars."},
            {"UnsupportedClassVersionError", "The classes were compiled for a newer Java than the one running them."},
            {"No such file or directory", "A program or file in the command was not found."},
            {"command not found", "A program in the command was not found."},
            {"Unrecognized option", "The JVM does not accept one of the options."}};

    /** The likely cause and the last lines of a failed launch's output, for the session message. */
    static String outputHint(Path log) {
        String text;
        try {
            byte[] all = Files.readAllBytes(log);
            text = Devices.stripAnsi(new String(all, Math.max(0, all.length - 8000), Math.min(all.length, 8000), StandardCharsets.UTF_8));
        } catch (IOException e) {
            return " See its output log.";
        }
        List<String> tail = new ArrayList<>();
        for (String l : text.split("\\R")) if (!l.isBlank() && !l.startsWith("[tornado-perf]")) tail.add(l.stripTrailing());
        if (tail.isEmpty()) return " The application printed nothing.";
        tail = tail.subList(Math.max(0, tail.size() - 4), tail.size());
        String hint = classVersionHint(text);
        if (hint.isEmpty()) for (String[] h : HINTS) if (text.contains(h[0])) { hint = h[1]; break; }
        return (hint.isEmpty() ? "" : " " + hint) + " Last output:\n" + String.join("\n", tail);
    }

    /** UnsupportedClassVersionError gives the class file versions it got and accepts (Java N = N + 44). */
    static String classVersionHint(String text) {
        Matcher got = Pattern.compile("class file version (\\d+)\\.\\d+").matcher(text);
        Matcher can = Pattern.compile("only recognizes class file versions up to (\\d+)\\.\\d+").matcher(text);
        if (!got.find() || !can.find()) return "";
        int built = Integer.parseInt(got.group(1)) - 44, runs = Integer.parseInt(can.group(1)) - 44;
        return "The classes were compiled for Java " + built + ", but Java " + runs + " runs them (the JDK of TornadoVM or of Settings). "
                + "Compile them for it with `javac --release " + runs + "`, or run the .java file itself so the toolkit compiles it for the right Java.";
    }
}
