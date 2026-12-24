// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Writer;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/**
 * Trace: profile any command that starts a TornadoVM JVM, however it is started.
 *
 * <p>The toolkit does not build the command line. It runs the user's own command with TornadoVM's
 * profiler settings injected through {@code JAVA_TOOL_OPTIONS}, which every JVM reads at start-up.
 * Optionally it waits until the application is ready, runs a workload command, and stops the
 * application cleanly so TornadoVM and JFR write their files. Everything goes into one session.
 *
 * <p>The <em>collect</em> variant is for applications started elsewhere (IDE, container, own
 * terminal): the toolkit prepares an output folder and the settings to paste; the user runs the
 * application and then asks the toolkit to collect.
 */
public final class Trace {
    private Trace() {}

    public static final List<String> SOURCES = List.of("tornado-profiler", "tornado-bytecodes", "tornado-kernels", "jfr");
    static final List<String> STOP_MODES = List.of("exit", "after-workload", "after-time", "manual");
    static final String JFR_NAME = "tornado-perf";
    static final String PICKED_UP = "Picked up JAVA_TOOL_OPTIONS";
    static final String OUTPUT_PREFIX = "tornado-perf-trace-";

    /** The trace settings, kept as JSON (session.json "config"). */
    public static final class Config {
        final ObjectNode data;

        private Config(ObjectNode data) { this.data = data; }

        public static Config fromJson(JsonNode in) {
            ObjectNode d = Json.object();
            d.put("name", "trace").put("command", "").put("shell", false).put("working_dir", "");
            d.putObject("env");
            d.set("sources", Json.toArray(List.of("tornado-profiler", "jfr")));
            d.put("ready", "none").put("ready_value", "").put("ready_timeout_s", 300.0).put("workload", "")
                    .put("stop", "exit").put("stop_after_s", 60.0).put("timeout_s", 3600.0).put("project", "");
            d.putArray("argv");
            d.putArray("app_managed");
            d.putArray("extra_jvm_options");
            d.put("app", "").put("app_depth", "");
            d.putObject("app_values");
            if (in != null && in.isObject()) {
                in.fields().forEachRemaining(e -> {
                    JsonNode def = d.get(e.getKey());
                    if (def == null || e.getValue().isNull()) return;  // only known fields, as TraceConfig.from_dict
                    JsonNode v = e.getValue();
                    if (def.isTextual()) d.put(e.getKey(), v.asText());
                    else if (def.isDouble()) d.put(e.getKey(), v.asDouble(def.asDouble()));
                    else if (def.isBoolean()) d.put(e.getKey(), v.asBoolean());
                    else if (def.isArray() && v.isArray()) d.set(e.getKey(), Json.toArray(Json.strings(v)));
                    else if (def.isObject() && v.isObject()) {
                        ObjectNode o = Json.object();
                        v.fields().forEachRemaining(f -> o.put(f.getKey(), f.getValue().asText()));
                        d.set(e.getKey(), o);
                    }
                });
            }
            return new Config(d);
        }

        String text(String f) { return d(f).asText(""); }
        double number(String f) { return d(f).asDouble(); }
        List<String> list(String f) { return Json.strings(d(f)); }
        Map<String, String> map(String f) {
            Map<String, String> m = new LinkedHashMap<>();
            d(f).fields().forEachRemaining(e -> m.put(e.getKey(), e.getValue().asText()));
            return m;
        }
        private JsonNode d(String f) { return data.get(f); }

        public String name() { return text("name"); }
        public List<String> sources() { return list("sources"); }

        public void validate() {
            if (text("command").isBlank()) throw new IllegalArgumentException("Give the command that starts your application.");
            if (!STOP_MODES.contains(text("stop"))) throw new IllegalArgumentException("stop must be one of " + String.join(", ", STOP_MODES));
            if (text("stop").equals("after-workload") && text("workload").isBlank()) {
                throw new IllegalArgumentException("'Stop after the workload' needs a workload command.");
            }
            if (!List.of("none", "url", "port", "log").contains(text("ready"))) throw new IllegalArgumentException("ready must be none, url, port or log");
            if (!text("ready").equals("none") && text("ready_value").isBlank()) {
                throw new IllegalArgumentException("Give the URL, port or output text that means the application is ready.");
            }
            List<String> bad = sources().stream().filter(s -> !SOURCES.contains(s)).toList();
            if (!bad.isEmpty()) throw new IllegalArgumentException("Unknown sources: " + String.join(", ", bad));
        }

        /** Groups traces for history and before/after. */
        public String group() {
            return text("project").isEmpty() ? "trace:" + Names.slug(name(), "trace", 0) : text("project");
        }
    }

    // -- the settings injected into the JVM -------------------------------------------------------

    /** JVM options for the selected sources, writing into {@code outDir} (a path without spaces). */
    public static List<String> jvmOptions(List<String> sources, Path outDir) {
        List<String> opts = new ArrayList<>();
        if (sources.contains("tornado-profiler")) {
            // log.profiler=True makes TornadoVM keep (and dump) the profile instead of only printing it.
            opts.addAll(List.of("-Dtornado.profiler=True", "-Dtornado.log.profiler=True",
                    "-Dtornado.profiler.dump.dir=" + outDir.resolve("profile.json")));
        }
        if (sources.contains("tornado-bytecodes")) {
            // To a file (not the application's output, which a long run would flood).
            opts.addAll(List.of("-Dtornado.dump.bytecodes.dir=" + outDir.resolve("bytecodes"), Adapters.BYTECODE_STYLE));
        }
        if (sources.contains("tornado-kernels")) {
            opts.addAll(List.of("-Dtornado.printKernel=True", "-Dtornado.print.kernel.dir=" + outDir.resolve("kernels.txt")));
        }
        if (sources.contains("jfr")) {
            // %p: one file per JVM when a command starts several (build tools, test forks).
            opts.add("-XX:StartFlightRecording=name=" + JFR_NAME + ",settings=profile,dumponexit=true,filename="
                    + outDir.resolve("recording-%p.jfr"));
        }
        return opts;
    }

    public static Map<String, String> injectedEnv(Map<String, String> base, List<String> options) {
        Map<String, String> env = new HashMap<>(base);
        String existing = env.getOrDefault("JAVA_TOOL_OPTIONS", "").strip();
        env.put("JAVA_TOOL_OPTIONS", (existing.isEmpty() ? "" : existing + " ") + String.join(" ", options));
        return env;
    }

    static final Pattern ASSIGNMENT = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*=");

    /** A command line split as a POSIX shell does for a simple command: leading NAME=value become
     *  environment variables, and ~ at the start of a word is expanded. Returns {argv, env}. */
    public static Object[] splitCommand(String command) {
        List<String> tokens = new ArrayList<>(Shell.split(command));
        Map<String, String> env = new LinkedHashMap<>();
        while (!tokens.isEmpty() && ASSIGNMENT.matcher(tokens.get(0)).find()) {
            String t = tokens.remove(0);
            int eq = t.indexOf('=');
            env.put(t.substring(0, eq), Launch.expand(t.substring(eq + 1)));
        }
        if (tokens.isEmpty()) throw new IllegalArgumentException("The command only sets variables; add the program to run.");
        return new Object[]{tokens.stream().map(Launch::expand).toList(), env};
    }

    // -- output folders ---------------------------------------------------------------------------

    static List<Path> outputBases() {
        List<Path> out = new ArrayList<>(List.of(Path.of(System.getProperty("java.io.tmpdir"))));
        if (!Command.IS_WINDOWS) out.add(Path.of("/tmp"));
        return out;
    }

    /** {@code path} if it is one of the toolkit's own trace output folders (a tornado-perf-trace-*
     *  folder directly in the temporary folder). The path comes from session.json, which can be
     *  crafted: files are moved out of it and it is deleted afterwards. */
    static Path ownOutputDir(String path) {
        Path folder = Path.of(path == null ? "" : path);
        Set<Path> bases = new LinkedHashSet<>();
        for (Path b : outputBases()) {
            try {
                if (Files.isDirectory(b)) bases.add(b.toRealPath());
            } catch (IOException ignored) {
                Log.swallowed(ignored);
                // not usable
            }
        }
        try {
            if (folder.getFileName() != null && folder.getFileName().toString().startsWith(OUTPUT_PREFIX)
                    && !Files.isSymbolicLink(folder) && Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)
                    && bases.contains(folder.toRealPath().getParent())) {
                return folder;
            }
        } catch (IOException ignored) {
            Log.swallowed(ignored);
            // falls through
        }
        throw new IllegalArgumentException("This session is not waiting for collected files (or they were already collected).");
    }

    /** A fresh folder whose path has no spaces: JAVA_TOOL_OPTIONS is split at spaces. */
    static Path outputDir() throws IOException {
        for (Path base : outputBases()) {
            if (base.toString().chars().noneMatch(Character::isWhitespace) && Files.isDirectory(base)) {
                // as Python's tempfile.mkdtemp: a short random name, created only by us
                String letters = "abcdefghijklmnopqrstuvwxyz0123456789_";
                java.security.SecureRandom random = new java.security.SecureRandom();
                for (int attempt = 0; attempt < 100; attempt++) {
                    StringBuilder name = new StringBuilder(OUTPUT_PREFIX);
                    for (int i = 0; i < 8; i++) name.append(letters.charAt(random.nextInt(letters.length())));
                    try {
                        Path dir = base.resolve(name.toString());
                        Files.createDirectory(dir);
                        if (!Command.IS_WINDOWS) Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
                        return dir;
                    } catch (java.nio.file.FileAlreadyExistsException e) {
                        // try another name
                    } catch (UnsupportedOperationException e) {
                        return base.resolve(name.toString());
                    }
                }
                return Files.createTempDirectory(base, OUTPUT_PREFIX);
            }
        }
        throw new IllegalArgumentException("No temporary folder without spaces in its path is available.");
    }

    // -- readiness, JVM discovery -----------------------------------------------------------------

    /** Whether a URL answers (any status below 500) or a port accepts connections. */
    static boolean answers(String ready, String value) {
        value = value.strip();
        if (ready.equals("url")) {
            try {
                HttpURLConnection c = (HttpURLConnection) URI.create(value).toURL().openConnection(Proxy.NO_PROXY);
                c.setConnectTimeout(2000);
                c.setReadTimeout(2000);
                int code = c.getResponseCode();
                c.disconnect();
                return code > 0 && code < 500;
            } catch (IOException | IllegalArgumentException | ClassCastException e) {
                return false;
            }
        }
        if (ready.equals("port")) {
            int colon = value.lastIndexOf(':');
            String host = colon < 0 || colon == 0 ? "127.0.0.1" : value.substring(0, colon);
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(host, Integer.parseInt(value.substring(colon + 1))), 1000);
                return true;
            } catch (IOException | IllegalArgumentException e) {
                return false;
            }
        }
        return false;
    }

    static Pattern readyPattern(String value) {
        try {
            return Pattern.compile(value.strip());
        } catch (PatternSyntaxException e) {
            return Pattern.compile(Pattern.quote(value.strip()));
        }
    }

    /** The JVMs jcmd sees on this machine. */
    static Set<Long> jvmPids(Environment env) {
        Set<Long> pids = new TreeSet<>();
        if (env.jdk.jcmd().isEmpty()) return pids;
        Matcher m = Pattern.compile("(?m)^\\s*(\\d+)\\s").matcher(Command.run(List.of(env.jdk.jcmd(), "-l"), Duration.ofSeconds(20), null, null).stdout());
        while (m.find()) pids.add(Long.parseLong(m.group(1)));
        return pids;
    }

    // -- collecting -------------------------------------------------------------------------------

    static String head(Path p, int chars) {
        try {
            byte[] b = Files.readAllBytes(p);
            String s = new String(b, 0, Math.min(b.length, chars * 4), StandardCharsets.UTF_8);
            return s.length() > chars ? s.substring(0, chars) : s;
        } catch (IOException e) {
            return "";
        }
    }

    static List<Path> files(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).sorted().toList();
        }
    }

    static long size(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0;
        }
    }

    static String stem(Path p) {
        String n = p.getFileName().toString();
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) : n;
    }

    /** Moves what the JVM(s) wrote into the session; returns notes about what was found. */
    static List<String> moveOutputs(Path outDir, Path runDir) throws IOException {
        List<String> notes = new ArrayList<>();
        List<Path> profiles = new ArrayList<>();
        for (Path p : files(outDir)) {
            String n = p.getFileName().toString().toLowerCase();
            boolean ext = n.endsWith(".json") || n.endsWith(".log") || n.endsWith(".txt");
            if (ext && !p.getParent().getFileName().toString().equals("bytecodes") && !p.getFileName().toString().equals("kernels.txt")
                    && head(p, 200_000).contains("TOTAL_TASK_GRAPH_TIME")) profiles.add(p);
        }
        if (!profiles.isEmpty()) {
            Path largest = profiles.stream().max(Comparator.comparingLong(Trace::size)).orElseThrow();
            Files.move(largest, runDir.resolve("profile.json"), StandardCopyOption.REPLACE_EXISTING);
            for (Path extra : profiles) {
                if (!extra.equals(largest) && Files.exists(extra)) {
                    Files.move(extra, runDir.resolve("profile-" + stem(extra) + ".json"), StandardCopyOption.REPLACE_EXISTING);
                }
            }
            if (profiles.size() > 1) notes.add(profiles.size() + " TornadoVM profiler files; the largest is analyzed.");
        }
        List<Path> bytecodes = files(outDir.resolve("bytecodes"));
        if (!bytecodes.isEmpty()) {
            try (Writer out = Files.newBufferedWriter(runDir.resolve("bytecodes.log"), StandardCharsets.UTF_8)) {
                for (Path part : bytecodes) out.write(read(part));
            }
        }
        Path kernels = outDir.resolve("kernels.txt");
        List<Path> kernelFiles = Files.isRegularFile(kernels) ? List.of(kernels) : files(kernels);
        if (!kernelFiles.isEmpty()) {
            try (Writer out = Files.newBufferedWriter(runDir.resolve("kernels.txt"), StandardCharsets.UTF_8)) {
                for (Path part : kernelFiles) out.write(read(part) + "\n");
            }
        }
        try (Stream<Path> s = Files.list(outDir)) {  // the app's own outputs, e.g. jitLLM's metrics (app-metrics.json)
            for (Path app : s.filter(p -> p.getFileName().toString().startsWith("app-") && Files.isRegularFile(p)).toList()) {
                Files.move(app, runDir.resolve(app.getFileName().toString()), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        List<Path> recordings;
        try (Stream<Path> s = Files.list(outDir)) {
            recordings = s.filter(p -> p.getFileName().toString().matches("recording.*\\.jfr"))
                    .sorted(Comparator.comparingLong(Trace::size).reversed()).toList();
        }
        for (int i = 0; i < recordings.size(); i++) {
            Path rec = recordings.get(i);
            Files.move(rec, runDir.resolve(i == 0 ? "recording.jfr" : rec.getFileName().toString()), StandardCopyOption.REPLACE_EXISTING);
        }
        if (recordings.size() > 1) {
            notes.add(recordings.size() + " JVMs were recorded (e.g. a build tool and the application); the largest JFR recording is analyzed.");
        }
        return notes;
    }

    static String read(Path p) throws IOException {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    /** The device the profiler names, matched to this machine's TornadoVM devices when possible. */
    static Target targetFromProfile(Environment env, JsonNode summary) {
        List<String> devices = Json.strings(summary == null ? null : summary.get("devices"));
        List<String> backends = Json.strings(summary == null ? null : summary.get("backends"));
        if (devices.isEmpty()) return null;
        String name = devices.get(0);
        String backend = backends.isEmpty() ? "" : Devices.normalizeBackend(backends.get(0));
        List<Target> matches = new ArrayList<>(env.tornado.targets.stream()
                .filter(t -> t.name.equals(name) || t.name.contains(name) || name.contains(t.name)).toList());
        matches.sort(Comparator.comparing(t -> !t.backend.equals(backend)));  // same backend first (PTX vs OpenCL)
        if (!matches.isEmpty()) return matches.get(0);
        return new Target(backends.isEmpty() ? "unknown" : backend, Devices.normalizeVendor(name), Devices.guessDeviceType(name), name);
    }

    /** Moves the outputs into the session, summarizes them and explains what is missing. */
    static void finish(Runner runner, Environment env, Session s, List<String> sources, Path runDir, Path outDir, boolean injected,
                       boolean anyOutput) throws IOException {
        outDir = ownOutputDir(outDir.toString());
        List<String> parts = new ArrayList<>(moveOutputs(outDir, runDir));
        if (!s.message().isEmpty()) parts.add(s.message());
        StringBuilder msg = new StringBuilder(String.join(" ", parts));
        SessionStore.deleteTree(outDir);
        Path base = runner.store.path(s.id());
        Adapters.Context ctx = new Adapters.Context(base, runDir, new Target("java", "other", "jvm", "JVM"), env.hardware.os(), env.tools,
                env.jdk.home(), env.jdk.jfr(), Json.object());
        for (String tool : sources) {
            Adapters.Adapter a = Adapters.ALL.get(tool);
            if (a != null) a.collect(ctx).forEach(art -> s.artifacts().add(art));
        }
        if (Files.isRegularFile(runDir.resolve("stdout.log"))) {
            s.artifacts().add(Adapters.artifact("app", "log", ctx.rel(runDir.resolve("stdout.log")), "Application output"));
        }
        if (Files.isRegularFile(runDir.resolve("app-metrics.json"))) {
            s.artifacts().add(Adapters.artifact("app", "metrics", ctx.rel(runDir.resolve("app-metrics.json")), "The application's own metrics"));
        }
        if (Files.isRegularFile(runDir.resolve("workload.log"))) {
            s.artifacts().add(Adapters.artifact("app", "log", ctx.rel(runDir.resolve("workload.log")), "Workload output"));
        }
        runner.store.resummarize(s);
        if (!s.config().path("app").asText("").isEmpty()) s.summaries().set("app", AppMetrics.appSummary(base, s));
        Target target = targetFromProfile(env, s.summaries().get("tornado-profiler"));
        if (target != null) s.json().set("target", target.toJson());
        if (!injected && anyOutput) {
            msg.append(" No JVM reported 'Picked up JAVA_TOOL_OPTIONS': the command may not start a JVM, "
                    + "or it clears the environment of its child processes.");
        }
        boolean profiled = false;
        for (JsonNode a : s.artifacts()) if (Json.text(a, "tool").equals("tornado-profiler")) profiled = true;
        if (sources.contains("tornado-profiler") && !profiled) {
            msg.append(" No TornadoVM profiler output was written: check that the application uses "
                    + "TornadoVM, that it ran some task graphs, and that it stopped cleanly.");
        }
        s.message(msg.toString().strip());
    }

    /** The JDK a command starts, when it calls java by path (e.g. .../jdk-27.jdk/Contents/Home/bin/java). */
    static String commandJdk(String command) {
        String first;
        try {
            first = Command.IS_WINDOWS ? command.strip().split("\\s+")[0] : ((List<?>) splitCommand(command)[0]).get(0).toString();
        } catch (RuntimeException e) {
            return "";
        }
        Path path = Path.of(first.replace("\"", ""));
        if (path.getFileName() == null || !List.of("java", "java.exe").contains(path.getFileName().toString().toLowerCase())) return "";
        List<String> names = new ArrayList<>();
        path.forEach(p -> names.add(p.toString()));
        for (int i = names.size() - 1; i >= 0; i--) {
            String part = names.get(i);
            if (Pattern.compile("jdk|jre|java|openjdk|graal|zulu|temurin|corretto", Pattern.CASE_INSENSITIVE).matcher(part).find()
                    && !part.equals("bin") && !part.equals("java")) return part + " (from the command)";
        }
        return path + " (from the command)";
    }

    /** The shell that runs a command string: sh on POSIX, cmd.exe on Windows. */
    static List<String> shell(String command) {
        // cmd /s /c drops the first and last quote of what follows: wrapped in one more pair, a command that starts with a
        // quoted program ("C:\Program Files\...\python.exe" "app.py") reaches cmd intact, and Java passes an argument that
        // is already quoted as it is
        return Command.IS_WINDOWS ? List.of("cmd.exe", "/d", "/s", "/c", "\"" + command + "\"") : List.of("/bin/sh", "-c", command);
    }

    // -- start and stop ---------------------------------------------------------------------------

    public static Session start(Runner runner, Environment env, Config cfg, boolean wait) throws IOException {
        cfg.validate();
        String ready = cfg.text("ready");
        if ((ready.equals("url") || ready.equals("port")) && answers(ready, cfg.text("ready_value"))) {
            throw new IllegalArgumentException("Something is already answering at " + cfg.text("ready_value") + " before the application "
                    + "starts — probably a running copy of it. Quit that copy (or change the port in the command and in 'Ready when'), "
                    + "then start the trace again.");
        }
        if (cfg.sources().contains("jfr") && (env.tools.get("jfr") == null || !env.tools.get("jfr").installed)) {
            throw new IllegalArgumentException("JFR needs a JDK 11 or later (set JAVA_HOME).");
        }
        Path outDir = outputDir();
        String outPath = outDir.toString();
        List<String> injectedSources = cfg.sources().stream().filter(x -> !cfg.list("app_managed").contains(x)).toList();
        List<String> options = new ArrayList<>(jvmOptions(injectedSources, outDir));
        cfg.list("extra_jvm_options").forEach(o -> options.add(o.replace("{out}", outPath)));

        Session s = runner.store.create(cfg.name(), "trace", Session.RUNNING);
        s.json().set("tools", Json.toArray(cfg.sources()));
        ObjectNode config = cfg.data.deepCopy();
        config.set("jvm_options", Json.toArray(options));
        s.json().set("config", config);
        s.json().put("project", cfg.group());
        ObjectNode target = s.json().putObject("target");
        target.put("backend", "").put("vendor", "").put("device_type", "").put("name", "(detected after the run)")
                .put("key", "trace").put("label", "detected from the profiler");
        ObjectNode environment = s.json().putObject("environment");
        String jdk = commandJdk(cfg.text("command"));
        environment.put("os", env.hardware.os()).put("os_release", env.hardware.osRelease()).put("cpu", env.hardware.cpuModel())
                .put("tornado_version", env.tornado.version)
                .put("jdk", jdk.isEmpty() ? (env.jdk.vendor() + " " + env.jdk.version()).strip() : jdk);
        runner.store.save(s);
        Runner.Handle h = new Runner.Handle(s.id());
        runner.handles.put(s.id(), h);
        h.thread = new Thread(() -> work(runner, env, cfg, s, h, outDir, options), "trace-" + s.id());
        h.thread.setDaemon(true);
        h.thread.start();
        if (wait) {
            Runner.join(h);
            return runner.store.get(s.id());
        }
        return s;
    }

    /** What the reader thread saw in the application's output. */
    static final class Output {
        volatile boolean ready, pickedUp, any;
        final List<String> lines = new ArrayList<>();

        synchronized void add(String line) {
            lines.add(line);
            if (lines.size() > 2000) lines.subList(0, lines.size() - 2000).clear();
        }

        /** The application's last lines, for messages. */
        synchronized String tail() {
            List<String> l = lines.stream().filter(x -> !x.startsWith("[trace]") && !x.contains(PICKED_UP)).toList();
            l = l.subList(Math.max(0, l.size() - 8), l.size());
            return l.isEmpty() ? "" : "Last output: " + String.join(" | ", l);
        }
    }

    static void work(Runner runner, Environment env, Config cfg, Session s, Runner.Handle h, Path outDir, List<String> options) {
        Path base = runner.store.path(s.id());
        Path runDir = base.resolve("pass-1");
        String outPath = outDir.toString();
        StringBuilder message = new StringBuilder();
        Output output = new Output();
        Process proc = null;
        MeasureLock lock = null;
        try {
            Files.createDirectories(runDir);
            List<String> argv;
            Map<String, String> cmdEnv = new LinkedHashMap<>();
            try {
                if (!cfg.list("argv").isEmpty()) {
                    argv = cfg.list("argv").stream().map(a -> a.replace("{out}", outPath)).toList();
                } else if (cfg.data.get("shell").asBoolean() || Command.IS_WINDOWS) {
                    argv = shell(cfg.text("command"));
                } else {
                    Object[] split = splitCommand(cfg.text("command"));
                    @SuppressWarnings("unchecked") List<String> a = (List<String>) split[0];
                    @SuppressWarnings("unchecked") Map<String, String> e = (Map<String, String>) split[1];
                    argv = a;
                    cmdEnv.putAll(e);
                }
            } catch (IllegalArgumentException e) {
                s.status(Session.FAILED).message("Cannot read the command: " + e.getMessage());
                return;
            }
            Map<String, String> base0 = new HashMap<>(System.getenv());
            base0.putAll(cmdEnv);
            cfg.map("env").forEach((k, v) -> base0.put(k, v.replace("{out}", outPath)));
            Map<String, String> procEnv = injectedEnv(base0, options);
            if (!env.tornado.sdk.isEmpty()) procEnv.putIfAbsent("TORNADO_SDK", env.tornado.sdk);
            // one measurement at a time on this machine; with per-device locks, the app may use any device
            lock = runner.acquireMeasurement(s, h, env.targets().stream().map(Target::key).toList());
            if (lock == null) return;
            if (!s.status().equals(Session.RUNNING)) {
                s.status(Session.RUNNING);
                runner.save(s);
            }
            Files.writeString(runDir.resolve("command.txt"), cfg.text("command") + "\n\nJAVA_TOOL_OPTIONS=" + procEnv.get("JAVA_TOOL_OPTIONS") + "\n");
            boolean jfr = cfg.sources().contains("jfr");
            Set<Long> before = jfr ? jvmPids(env) : Set.of();
            long start = System.nanoTime();
            ObjectNode record = s.passes().addObject();
            record.put("index", 1);
            record.set("tools", Json.toArray(cfg.sources()));
            record.set("command", Json.toArray(cfg.list("argv").isEmpty() ? List.of(cfg.text("command")) : argv));
            record.putNull("exit_code");
            record.putNull("wall_time_s");
            record.put("dir", "pass-1");

            ProcessBuilder pb = new ProcessBuilder(argv).redirectErrorStream(true);
            pb.environment().clear();
            pb.environment().putAll(procEnv);
            if (!cfg.text("working_dir").isEmpty()) pb.directory(Path.of(Launch.expand(cfg.text("working_dir"))).toFile());
            Writer out = Files.newBufferedWriter(runDir.resolve("stdout.log"), StandardCharsets.UTF_8);
            try {
                proc = pb.start();
            } catch (IOException e) {
                out.close();
                throw new IllegalArgumentException("Could not start the command: " + e.getMessage());
            }
            proc.getOutputStream().close();
            h.process = proc;
            String ready = cfg.text("ready");
            Pattern logReady = ready.equals("log") ? readyPattern(cfg.text("ready_value")) : null;
            Process p = proc;
            Thread reader = new Thread(() -> {
                try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)); out) {
                    String line;
                    while ((line = in.readLine()) != null) {
                        out.write(line);
                        out.write('\n');
                        out.flush();
                        h.log(line);
                        output.add(line);
                        output.any = true;
                        if (line.contains(PICKED_UP)) output.pickedUp = true;
                        // Only the application's output: the toolkit's own "[trace] …" lines quote the pattern.
                        if (logReady != null && logReady.matcher(line).find()) output.ready = true;
                    }
                } catch (IOException ignored) {
                    Log.swallowed(ignored);
                    // the process ended
                }
            }, "trace-output");
            reader.setDaemon(true);
            reader.start();
            long deadline = System.currentTimeMillis() + (long) (cfg.number("timeout_s") * 1000);

            // 1. wait until ready
            long readyAt = System.currentTimeMillis();
            if (!ready.equals("none")) {
                note(h, output, "[trace] waiting until ready (" + ready + ": " + cfg.text("ready_value") + ") …");
                long limit = System.currentTimeMillis() + (long) (cfg.number("ready_timeout_s") * 1000);
                while (!(ready.equals("log") ? output.ready : answers(ready, cfg.text("ready_value")))) {
                    if (!proc.isAlive()) {
                        reader.join(5000);
                        String tail = output.tail();
                        throw new IllegalArgumentException("The application exited (code " + proc.exitValue() + ") before it was ready."
                                + (tail.isEmpty() ? " The application printed nothing." : " " + tail));
                    }
                    if (h.cancelled) throw new IllegalArgumentException("Cancelled.");
                    if (System.currentTimeMillis() > limit || h.stopRequested) {
                        String tail = output.tail();
                        throw new IllegalArgumentException(String.format("The application did not become ready within %.0f s (%s: %s).",
                                cfg.number("ready_timeout_s"), ready, cfg.text("ready_value"))
                                + (tail.isEmpty() ? " The application printed nothing." : " " + tail));
                    }
                    Thread.sleep(500);
                }
                readyAt = System.currentTimeMillis();
                note(h, output, String.format("[trace] ready after %.1f s", (System.nanoTime() - start) / 1e9));
            }

            // 2. workload
            Process workload = null;
            if (!cfg.text("workload").isBlank()) {
                note(h, output, "[trace] workload: " + cfg.text("workload"));
                ProcessBuilder wb = new ProcessBuilder(shell(cfg.text("workload"))).redirectErrorStream(true)
                        .redirectOutput(runDir.resolve("workload.log").toFile());
                wb.environment().putAll(cfg.map("env"));
                if (!cfg.text("working_dir").isEmpty()) wb.directory(Path.of(Launch.expand(cfg.text("working_dir"))).toFile());
                workload = wb.start();
            }
            // 3. wait for the stop condition
            String stop = cfg.text("stop");
            while (proc.isAlive()) {
                long now = System.currentTimeMillis();
                if (h.cancelled || h.stopRequested || now > deadline) {
                    if (now > deadline) message.append(String.format("Stopped after the %.0f s time limit. ", cfg.number("timeout_s")));
                    break;
                }
                if (stop.equals("after-workload") && workload != null && !workload.isAlive()) {
                    note(h, output, "[trace] workload finished (exit code " + workload.exitValue() + "); stopping");
                    break;
                }
                if (stop.equals("after-time") && now - readyAt > cfg.number("stop_after_s") * 1000) {
                    note(h, output, String.format("[trace] %.0f s elapsed; stopping", cfg.number("stop_after_s")));
                    break;
                }
                Thread.sleep(250);
            }
            if (workload != null && workload.isAlive()) workload.destroy();
            else if (workload != null && workload.exitValue() != 0) {
                message.append("The workload exited with code ").append(workload.exitValue())
                        .append(" (see Workload output): check its URL/port and command. ");
            }
            // 4. stop cleanly: dump JFR first (works on every OS), then end the process tree
            boolean exitedByItself = !proc.isAlive();
            if (proc.isAlive()) {
                if (jfr) {
                    Set<Long> started = new TreeSet<>(jvmPids(env));
                    started.removeAll(before);
                    for (long pid : started) {
                        Command.run(List.of(env.jdk.jcmd(), String.valueOf(pid), "JFR.dump", "name=" + JFR_NAME,
                                "filename=" + outDir.resolve("recording-" + pid + ".jfr")), Duration.ofSeconds(60), null, null);
                    }
                }
                Runner.stopTree(proc, 30);
            }
            reader.join(30_000);
            int code = proc.waitFor();
            double wall = (System.nanoTime() - start) / 1e9;
            record.put("exit_code", code).put("wall_time_s", wall);
            if (wall < 5 && !stop.equals("exit")) message.append(String.format("The application ran for only %.1f s. ", wall));
            s.message(message.toString().strip());
            finish(runner, env, s, cfg.sources(), runDir, outDir, output.pickedUp, output.any);
            if (h.cancelled) {
                s.status(Session.CANCELLED);
            } else if (exitedByItself && code != 0) {
                // The application ended on its own with an error (not stopped by the toolkit).
                String tail = output.tail();
                s.status(Session.FAILED).message(String.format("The application exited with code %d after %.1f s. ", code, wall)
                        + (tail.isEmpty() ? "" : tail + " ") + s.message());
            } else {
                s.status(Session.COMPLETED);
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            s.message("");
            if (proc != null && proc.isAlive()) Runner.stopTree(proc, 10);
            try {
                finish(runner, env, s, cfg.sources(), runDir, outDir, output.pickedUp, output.any);
            } catch (Exception ignored) {
                Log.swallowed(ignored);
                // report the first problem
            }
            String why = e.getMessage() == null ? e.toString() : e.getMessage();
            s.status(Session.FAILED).message((why + " " + s.message()).strip());
        } finally {
            if (lock != null) {
                Runner.noteConcurrent(s, lock);
                lock.release();
            }
            s.message(s.message().strip());
            runner.save(s);
            runner.handles.remove(s.id());
        }
    }

    /** A status line of the toolkit's own, in the live log (never matched as "ready"). */
    static void note(Runner.Handle h, Output output, String line) {
        h.log(line);
        output.add(line);
    }

    /** Asks a running trace to stop the application cleanly and collect. */
    public static boolean stop(Runner runner, String sessionId) {
        Runner.Handle h = runner.handles.get(sessionId);
        if (h == null) return false;
        h.stopRequested = true;
        return true;
    }

    // -- collect variant: the user starts the application -----------------------------------------

    /** A session waiting for the files, and how to start the application so that it writes them. */
    public static Object[] prepareCollect(Runner runner, Environment env, String name, List<String> sources) throws IOException {
        List<String> bad = sources.stream().filter(x -> !SOURCES.contains(x)).toList();
        if (!bad.isEmpty()) throw new IllegalArgumentException("Unknown sources: " + String.join(", ", bad));
        Path outDir = outputDir();
        List<String> options = jvmOptions(sources, outDir);
        String value = String.join(" ", options);
        String n = name == null || name.isEmpty() ? "collect" : name;
        Session s = runner.store.create(n, "trace", Session.PENDING);
        s.json().set("tools", Json.toArray(sources));
        ObjectNode config = s.json().putObject("config");
        config.put("name", name == null ? "" : name);
        config.set("sources", Json.toArray(sources));
        config.put("out_dir", outDir.toString());
        config.set("jvm_options", Json.toArray(options));
        config.put("collect", true);
        s.json().put("project", "trace:" + Names.slug(n, "collect", 0));
        s.json().putObject("environment").put("os", env.hardware.os()).put("jdk", (env.jdk.vendor() + " " + env.jdk.version()).strip());
        runner.store.save(s);
        Path output = outDir.resolve("stdout.log");
        ObjectNode how = Json.object();
        how.put("out_dir", outDir.toString()).put("jvm_options", value)
                .put("posix_shell", "export JAVA_TOOL_OPTIONS=" + Shell.quote(value))
                .put("powershell", "$env:JAVA_TOOL_OPTIONS = '" + value + "'")
                .put("cmd", "set JAVA_TOOL_OPTIONS=" + value)
                .put("docker", "-e JAVA_TOOL_OPTIONS=" + Shell.quote(value) + " -v " + outDir + ":" + outDir)
                .put("output_file", output.toString())
                .put("needs_output", sources.contains("tornado-bytecodes") || sources.contains("tornado-kernels"));
        return new Object[]{s, how};
    }

    public static Session finishCollect(Runner runner, Environment env, String sessionId) throws IOException {
        Session s = runner.store.get(sessionId);
        if (!s.config().path("collect").asBoolean(false) || !s.origin().isEmpty()) {
            throw new IllegalArgumentException("This session is not waiting for collected files (or they were already collected).");
        }
        Path outDir = ownOutputDir(Json.text(s.config(), "out_dir"));
        Path runDir = runner.store.path(s.id()).resolve("pass-1");
        Files.createDirectories(runDir);
        Path output = outDir.resolve("stdout.log");
        boolean injected = false, any = false;
        if (Files.isRegularFile(output)) {
            Files.move(output, runDir.resolve("stdout.log"), StandardCopyOption.REPLACE_EXISTING);
            String text = read(runDir.resolve("stdout.log"));
            any = !text.isEmpty();
            injected = text.contains(PICKED_UP);
        }
        ObjectNode record = s.passes().addObject();
        record.put("index", 1);
        record.set("tools", Json.toArray(s.tools()));
        record.set("command", Json.toArray(List.of("(started outside the toolkit)")));
        record.put("exit_code", 0).putNull("wall_time_s");
        record.put("dir", "pass-1");
        finish(runner, env, s, s.tools(), runDir, outDir, injected, any);
        s.config().put("collect", false);
        boolean found = false;
        for (JsonNode a : s.artifacts()) if (SOURCES.contains(Json.text(a, "tool"))) found = true;
        s.status(found ? Session.COMPLETED : Session.FAILED);
        if (!found) {
            s.message(("Nothing was collected. Was the application started with the settings shown, and did it "
                    + "stop before collecting? " + s.message()).strip());
        }
        runner.save(s);
        return s;
    }

    /** The JSON list of the recorded artifacts' tools (for tests). */
    static List<String> artifactTools(Session s) {
        List<String> out = new ArrayList<>();
        ArrayNode a = s.artifacts();
        a.forEach(x -> out.add(Json.text(x, "tool")));
        return out;
    }
}
