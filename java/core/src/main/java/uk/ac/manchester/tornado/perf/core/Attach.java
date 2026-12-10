// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Attach to a JVM that is already running (servers, long jobs, LLM inference); a port of attach.py.
 *
 * <p>JFR is started with {@code jcmd <pid> JFR.start}, records for a fixed duration, and is
 * summarized like a normal run. TornadoVM's own profiler cannot be switched on in a running JVM,
 * so attach sessions only have JVM-level data. Also: the start command of a running JVM, which
 * Trace uses to start a profiled copy.
 */
public final class Attach {
    private Attach() {}

    public static final List<String> TOOLS = List.of("jfr", "async-profiler");

    public record Jvm(long pid, String main, boolean tornado) {
        public ObjectNode toJson() {
            ObjectNode o = Json.object();
            o.put("pid", pid).put("main", main).put("tornado", tornado);
            return o;
        }
    }

    static final Pattern JCMD_LINE = Pattern.compile("^\\s*(\\d+)\\s*(.*)$");

    public static List<Jvm> parseJcmdList(String output) {
        List<Jvm> out = new ArrayList<>();
        for (String line : output.split("\\R")) {
            Matcher m = JCMD_LINE.matcher(line);
            if (!m.matches()) continue;
            String main = m.group(2).strip();
            if (main.startsWith("jdk.jcmd/") || main.endsWith("JCmd") || main.contains("sun.tools.jcmd")) continue;
            out.add(new Jvm(Long.parseLong(m.group(1)), main.isEmpty() ? "(unknown main class)" : main, main.toLowerCase().contains("tornado")));
        }
        return out;
    }

    static String jcmd(Environment env, String what) {
        if (env.jdk.jcmd().isEmpty()) throw new IllegalArgumentException("jcmd not found: " + what + " needs a JDK (set JAVA_HOME).");
        return env.jdk.jcmd();
    }

    public static List<Jvm> listJvms(Environment env) {
        // not the toolkit itself: the Java edition is a JVM too (the Python edition never shows up here)
        long self = ProcessHandle.current().pid();
        return parseJcmdList(Command.run(List.of(jcmd(env, "attach"), "-l"), Duration.ofSeconds(30), null, null).stdout()).stream()
                .filter(j -> j.pid() != self).toList();
    }

    static Target target(long pid, String main) {
        String name = "PID " + pid + " · " + main;
        return new Target("jvm", "other", "jvm", name.length() > 120 ? name.substring(0, 120) : name);
    }

    /** Records a running JVM for {@code durationS} seconds into a new "attach" session. */
    public static Session start(Runner runner, Environment env, long pid, String main, List<String> toolsIn, double durationS, String name,
                                boolean wait) throws IOException {
        List<String> tools = toolsIn.stream().filter(TOOLS::contains).toList();
        if (tools.isEmpty()) tools = List.of("jfr");
        for (String tool : tools) {
            Tools.Status st = env.tools.get(tool);
            if (st == null || !st.installed) throw new IllegalArgumentException(Adapters.ALL.get(tool).name() + " is not available.");
        }
        String jcmd = tools.contains("jfr") ? jcmd(env, "attach with JFR") : "";
        if (tools.contains("async-profiler") && env.tools.get("async-profiler").path.isEmpty()) throw new IllegalArgumentException("asprof not found.");
        String m = main == null ? "" : main;
        String first = m.isBlank() ? "" : m.strip().split("\\s+")[0];
        String shortName = first.substring(first.lastIndexOf('.') + 1);
        if (shortName.isEmpty()) shortName = "JVM";
        Session s = runner.store.create(name == null || name.isEmpty() ? "attach · " + shortName + " (pid " + pid + ")" : name, "attach", Session.PENDING);
        s.json().set("target", target(pid, m).toJson());
        s.json().set("tools", Json.toArray(tools));
        ObjectNode config = s.json().putObject("config");
        config.put("pid", pid).put("duration_s", durationS).put("main", m).put("command_line", m);
        s.json().putObject("environment").put("os", env.hardware.os()).put("jdk", env.jdk.vendor() + " " + env.jdk.version());
        runner.store.save(s);
        Runner.Handle h = new Runner.Handle(s.id());
        runner.handles.put(s.id(), h);
        List<String> chosen = tools;
        h.thread = new Thread(() -> work(runner, env, jcmd, s, h, pid, chosen, durationS), "attach-" + s.id());
        h.thread.setDaemon(true);
        h.thread.start();
        if (wait) {
            Runner.join(h);
            return runner.store.get(s.id());
        }
        return s;
    }

    static void work(Runner runner, Environment env, String jcmd, Session s, Runner.Handle h, long pid, List<String> tools, double durationS) {
        Path base = runner.store.path(s.id());
        Path runDir = base.resolve("pass-1");
        List<String> log = new ArrayList<>();
        Process asprof = null;
        Thread asprofOut = null;
        StringBuffer asprofText = new StringBuffer();
        try {
            Files.createDirectories(runDir);
            Adapters.Context ctx = new Adapters.Context(base, runDir, Target.JAVA_BASELINE, env.hardware.os(), env.tools, env.jdk.home(),
                    env.jdk.jfr(), Json.object());
            s.status(Session.RUNNING);
            runner.save(s);
            long start = System.nanoTime();
            // jcmd sends its arguments to the JVM as one line split at spaces, so a path such as
            // ".../Application Support/..." would break. JFR writes to a temporary path without
            // spaces; the file is moved into the session afterwards.
            String tag = UUID.randomUUID().toString().replace("-", "");
            Path tmp = Path.of(System.getProperty("java.io.tmpdir")).resolve("tornado-perf-" + tag.substring(0, 12) + ".jfr");
            if (tmp.toString().contains(" ") && Files.isDirectory(Path.of("/tmp"))) tmp = Path.of("/tmp").resolve(tmp.getFileName());
            String rec = "tornado-perf-" + tag.substring(12, 20);
            boolean withJfr = tools.contains("jfr");
            if (withJfr) {
                Command.Result r = Command.run(List.of(jcmd, String.valueOf(pid), "JFR.start", "name=" + rec, "settings=profile",
                        "duration=" + (int) durationS + "s", "filename=" + tmp), Duration.ofSeconds(60), null, null);
                log.add(r.output().strip());
                h.log(r.output().strip());
                if (!r.ok()) {
                    String out = r.output().strip();
                    throw new IllegalArgumentException("jcmd JFR.start failed: " + out.substring(0, Math.min(300, out.length())));
                }
            }
            if (tools.contains("async-profiler")) {
                Path out = runDir.resolve("async-profiler.collapsed");
                asprof = new ProcessBuilder(env.tools.get("async-profiler").path, "-d", String.valueOf((int) durationS), "-e", "cpu", "-o", "collapsed",
                        "-f", out.toString(), String.valueOf(pid)).redirectErrorStream(true).start();
                asprof.getOutputStream().close();
                asprofOut = drain(asprof, asprofText);
                h.process = asprof;
            }
            long end = System.currentTimeMillis() + (long) (durationS * 1000);
            while (System.currentTimeMillis() < end && !h.cancelled) Thread.sleep(250);  // recording
            long settle = System.currentTimeMillis() + 15_000;  // JFR writes its file and asprof exits shortly after the duration
            while (!h.cancelled && System.currentTimeMillis() < settle) {
                boolean jfrDone = !withJfr || (Files.isRegularFile(tmp) && Files.size(tmp) > 0);
                if (jfrDone && (asprof == null || !asprof.isAlive())) break;
                Thread.sleep(250);
            }
            if (h.cancelled && withJfr) {
                Command.run(List.of(jcmd, String.valueOf(pid), "JFR.stop", "name=" + rec, "filename=" + tmp), Duration.ofSeconds(60), null, null);
            }
            if (asprof != null) {
                if (!asprof.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) asprof.destroyForcibly();
                asprofOut.join(5000);
                for (String line : asprofText.toString().split("\\R")) if (!line.isEmpty()) log.add(line);
            }
            if (withJfr && Files.isRegularFile(tmp)) {
                Thread.sleep(500);  // let the JVM finish writing
                Files.move(tmp, runDir.resolve("recording.jfr"), StandardCopyOption.REPLACE_EXISTING);
            }
            Files.writeString(runDir.resolve("stdout.log"), String.join("\n", log));
            ObjectNode record = s.passes().addObject();
            record.put("index", 1);
            record.set("tools", Json.toArray(tools));
            record.set("command", Json.toArray(List.of("attach", String.valueOf(pid))));
            record.put("exit_code", 0).put("wall_time_s", (System.nanoTime() - start) / 1e9).put("dir", "pass-1");
            for (String tool : tools) Adapters.ALL.get(tool).collect(ctx).forEach(a -> s.artifacts().add(a));
            s.artifacts().add(Adapters.artifact("app", "log", ctx.rel(runDir.resolve("stdout.log")), "Attach log"));
            runner.store.resummarize(s);
            s.status(h.cancelled ? Session.CANCELLED : Session.COMPLETED);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            s.status(Session.FAILED).message(e.getMessage() == null ? e.toString() : e.getMessage());
        } finally {
            if (asprof != null && asprof.isAlive()) asprof.destroyForcibly();
            runner.save(s);
            runner.handles.remove(s.id());
        }
    }

    /** Collects a process's output on a daemon thread. */
    static Thread drain(Process p, StringBuffer sink) {
        Thread t = new Thread(() -> {
            try (var in = p.getInputStream()) {
                sink.append(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            } catch (IOException ignored) {
                // the process went away
            }
        }, "asprof-output");
        t.setDaemon(true);
        t.start();
        return t;
    }

    // -- the start command of a running JVM (used by Trace) ---------------------------------------

    static final List<String> INJECTED_PREFIXES = List.of("-Dtornado.profiler", "-Dtornado.log.profiler", "-Dtornado.print.bytecodes",
            "-Dtornado.printKernel", "-XX:StartFlightRecording");
    static final List<String> ENV_OPTION_VARS = List.of("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS");

    /** Fields of {@code jcmd <pid> VM.command_line}. */
    public static Map<String, String> parseCommandLine(String text) {
        Map<String, String> out = new LinkedHashMap<>(Map.of("jvm_args", "", "java_command", "", "class_path", ""));
        for (String line : text.split("\\R")) {
            if (line.startsWith("jvm_args:")) out.put("jvm_args", after(line));
            else if (line.startsWith("java_command:")) out.put("java_command", after(line));
            else if (line.startsWith("java_class_path")) out.put("class_path", after(line));
        }
        return out;
    }

    static String after(String line) { return line.substring(line.indexOf(':') + 1).strip(); }

    public static Map<String, String> parseProperties(String text) {
        Map<String, String> props = new LinkedHashMap<>();
        for (String line : text.split("\\R")) {
            int eq = line.indexOf('=');
            if (eq >= 0 && !line.startsWith("#")) {
                props.put(line.substring(0, eq).strip(), line.substring(eq + 1).strip().replace("\\:", ":").replace("\\\\", "\\"));
            }
        }
        return props;
    }

    static List<String> words(String s) {
        return s == null || s.isBlank() ? List.of() : List.of(s.strip().split("\\s+"));
    }

    /**
     * A runnable {@code java …} command rebuilt from what a running JVM reports about itself.
     * Options that came from environment variables (JAVA_TOOL_OPTIONS etc. of this environment) and
     * profiler settings injected by an earlier trace are left out: the trace adds its own. Arguments
     * are split at spaces (the JVM reports them joined), so check arguments that contained spaces.
     */
    public static ObjectNode buildJvmCommand(Map<String, String> cmdline, Map<String, String> props, Map<String, String> ownEnv, boolean windows) {
        Set<String> envTokens = new HashSet<>();
        for (String var : ENV_OPTION_VARS) envTokens.addAll(words(ownEnv.getOrDefault(var, "")));
        List<String> jvmArgs = words(cmdline.getOrDefault("jvm_args", "")).stream()
                .filter(a -> INJECTED_PREFIXES.stream().noneMatch(a::startsWith) && !envTokens.contains(a)).toList();
        List<String> command = words(cmdline.getOrDefault("java_command", ""));
        if (command.isEmpty()) throw new IllegalArgumentException("The JVM did not report its command (it may have been started through JNI).");
        String javaHome = props.getOrDefault("java.home", "");
        String java = javaHome.isEmpty() ? "java" : Path.of(javaHome, "bin", windows ? "java.exe" : "java").toString();
        String first = command.get(0);
        List<String> args = new ArrayList<>(command.subList(1, command.size()));
        List<String> notes = new ArrayList<>();
        // Servers started by a desktop app often watch that app's process and exit when it is gone.
        for (int i = 0; i < args.size(); i++) {
            if (args.get(i).matches("--parent-?pid(=\\d+)?")) {
                int drop = args.get(i).contains("=") ? 1 : 2;
                List<String> gone = args.subList(i, Math.min(args.size(), i + drop));
                notes.add("Removed '" + String.join(" ", gone) + "': the copy should not stop when the original parent application closes.");
                gone.clear();
                break;
            }
        }
        String classPath = cmdline.getOrDefault("class_path", "");
        List<String> launch = new ArrayList<>();
        if (!props.getOrDefault("jdk.module.main", "").isEmpty()) {
            launch.addAll(List.of("-m", first));
        } else if (first.toLowerCase().endsWith(".jar") && (classPath.isEmpty() || classPath.equals(first))) {
            launch.addAll(List.of("-jar", first));
        } else {
            if (!classPath.isEmpty()) launch.addAll(List.of("-cp", classPath));
            launch.add(first);
        }
        List<String> argv = new ArrayList<>();
        argv.add(java);
        argv.addAll(jvmArgs);
        argv.addAll(launch);
        argv.addAll(args);
        String joined = String.join(" ", argv);
        Matcher port = Pattern.compile("(?:--port[= ]|-Dserver\\.port=|-Dquarkus\\.http\\.port=|-Dmicronaut\\.server\\.port=)(\\d+)").matcher(joined);
        Matcher host = Pattern.compile("--host[= ](\\S+)").matcher(joined);
        boolean hasPort = port.find();
        String readyUrl = hasPort ? "http://" + (host.find() ? host.group(1) : "127.0.0.1") + ":" + port.group(1) + "/" : "";
        if (args.contains("--open")) notes.add("The arguments contain --open, which opens a browser on every start; you may want to remove it.");
        if (hasPort) {
            notes.add("Looks like a server on port " + port.group(1) + ": stop the running copy before tracing, so the traced one can use the port.");
        }
        String name;
        if (first.toLowerCase().endsWith(".jar")) {
            String file = Path.of(first).getFileName().toString();
            name = file.contains(".") ? file.substring(0, file.lastIndexOf('.')) : file;
        } else {
            String last = first.substring(first.lastIndexOf('/') + 1);
            name = last.substring(last.lastIndexOf('.') + 1);
        }
        ObjectNode o = Json.object();
        o.set("argv", Json.toArray(argv));
        o.put("command", windows ? Commands.list2cmdline(argv) : Shell.join(argv));
        o.put("working_dir", props.getOrDefault("user.dir", "")).put("ready_url", readyUrl).put("name", name.isEmpty() ? "app" : name);
        o.set("notes", Json.toArray(notes));
        return o;
    }

    public static ObjectNode jvmCommand(Environment env, long pid) {
        String jcmd = jcmd(env, "this");
        Command.Result cmd = Command.run(List.of(jcmd, String.valueOf(pid), "VM.command_line"), Duration.ofSeconds(30), null, null);
        Command.Result props = Command.run(List.of(jcmd, String.valueOf(pid), "VM.system_properties"), Duration.ofSeconds(30), null, null);
        if (!cmd.ok() || !cmd.stdout().contains("java_command")) {
            String out = cmd.output().strip();
            throw new IllegalArgumentException("Could not read the command of process " + pid + ": " + out.substring(Math.max(0, out.length() - 300)));
        }
        return buildJvmCommand(parseCommandLine(cmd.stdout()), parseProperties(props.stdout()), System.getenv(), Command.IS_WINDOWS);
    }
}
