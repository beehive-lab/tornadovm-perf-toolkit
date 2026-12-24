// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Trace and attach, against the stand-in application (java/testdata/fake_app.py). */
class TraceTest {
    static final Path DATA = RunnerTest.DATA;

    @TempDir
    Path tmp;
    Environment env;
    Runner runner;
    String python;

    @BeforeEach
    void setUp() throws Exception {
        python = Command.which("python3").or(() -> Command.which("python")).map(Path::toString).orElse(null);
        Path bin = Files.createDirectories(tmp.resolve("sdk/bin"));
        for (String f : List.of("devices_mixed.txt", "bytecodes.txt")) Files.copy(DATA.resolve(f), bin.resolve(f));
        Files.copy(DATA.resolve("fake_tornado.py"), bin.resolve("tornado.py"));
        Settings s = new Settings();
        s.tornadoSdk = tmp.resolve("sdk").toString();
        env = Environment.discover(s);
        runner = new Runner(new SessionStore(tmp.resolve("Application Support/sessions")));  // a space, as on macOS
    }

    String appCmd(String... args) {
        assumeTrue(python != null, "the stand-in application needs Python");
        List<String> all = new java.util.ArrayList<>(List.of(python, DATA.resolve("fake_app.py").toString()));
        all.addAll(List.of(args));
        return Command.IS_WINDOWS ? String.join(" ", all.stream().map(a -> "\"" + a + "\"").toList()) : Shell.join(all);
    }

    static Trace.Config cfg(Object... kv) {
        ObjectNode o = Json.object();
        for (int i = 0; i < kv.length; i += 2) o.set((String) kv[i], Json.MAPPER.valueToTree(kv[i + 1]));
        return Trace.Config.fromJson(o);
    }

    static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    static Session await(Runner runner, Session s) throws Exception {
        Runner.Handle h = runner.handles.get(s.id());
        if (h != null) h.thread.join(120_000);
        return runner.store.get(s.id());
    }

    @Test
    void optionsAndEnvironment() {
        List<String> opts = Trace.jvmOptions(List.of("tornado-profiler", "tornado-bytecodes", "jfr"), tmp);
        assertTrue(opts.contains("-Dtornado.profiler=True") && opts.contains("-Dtornado.log.profiler=True"));
        assertTrue(opts.contains("-Dtornado.dump.bytecodes.dir=" + tmp.resolve("bytecodes")));  // to a file, not the app output
        assertTrue(opts.contains("-Dtornado.print.bytecodes.style=legacy"));  // TornadoVM 8.3.1 prints a table by default
        assertTrue(opts.stream().anyMatch(o -> o.contains("recording-%p.jfr") && o.contains("dumponexit=true")));
        assertEquals("-Dexisting=1 -Da=b", Trace.injectedEnv(Map.of("JAVA_TOOL_OPTIONS", "-Dexisting=1"), List.of("-Da=b")).get("JAVA_TOOL_OPTIONS"));
        assertThrows(IllegalArgumentException.class, () -> cfg("command", "x", "stop", "after-workload").validate());
        assertThrows(IllegalArgumentException.class, () -> cfg("command", "").validate());
    }

    @Test
    void aProgramIsTracedAndRerun() throws Exception {
        Session s = Trace.start(runner, env, cfg("name", "matmul", "command", appCmd("program", "5"),
                "sources", List.of("tornado-profiler", "tornado-bytecodes", "tornado-kernels")), true);
        assertEquals("trace", s.kind());
        assertEquals(Session.COMPLETED, s.status(), s.message());
        assertEquals("ptx:2:0", s.target().get("key").asText());  // detected from the profiler (PTX before OpenCL)
        JsonNode pulse = s.summaries().get("tornado-profiler");
        assertEquals(500_000, pulse.get("metrics").get("kernel_time").asDouble());
        assertEquals(5, pulse.get("executions").asInt());
        assertEquals(15, s.summaries().get("tornado-bytecodes").get("metrics").get("executions").asInt());
        assertEquals(5, s.summaries().get("tornado-kernels").get("metrics").get("kernels").asInt());
        assertTrue(Advisor.advise(s, runner.store, List.of(), Map.of()).stream().anyMatch(f -> f.id().equals("transfers-dominate")));
        assertTrue(Files.readString(runner.store.path(s.id()).resolve("pass-1/stdout.log")).contains("Picked up JAVA_TOOL_OPTIONS"));
        // re-run and before/after work like for normal runs
        Session again = await(runner, runner.rerun(env, s.id(), null, false));
        assertEquals("trace", again.kind());
        assertEquals(Session.COMPLETED, again.status(), again.message());
        assertEquals(s.id(), Projects.previousRun(runner.store, again).id());
        assertFalse(Comparison.diff(s, again).get("rows").isEmpty());
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "servers are stopped with SIGTERM")
    void aServerIsTracedUntilItsWorkloadEnds() throws Exception {
        int port = freePort();
        String workload = Shell.join(List.of(python == null ? "python3" : python, "-c",
                "import urllib.request as u; [u.urlopen('http://127.0.0.1:" + port + "/work').read() for _ in range(4)]"));
        Session s = Trace.start(runner, env, cfg("name", "server", "command", appCmd("server", String.valueOf(port)), "ready", "url",
                "ready_value", "http://127.0.0.1:" + port + "/", "workload", workload, "stop", "after-workload",
                "sources", List.of("tornado-profiler", "jfr"), "ready_timeout_s", 30), true);
        assertEquals(Session.COMPLETED, s.status(), s.message());
        assertEquals(4, s.summaries().get("tornado-profiler").get("executions").asInt());
        boolean jfr = false;
        for (JsonNode a : s.artifacts()) if (a.get("kind").asText().equals("jfr")) jfr = true;
        assertTrue(jfr, "written on SIGTERM, %p resolved");
        String log = Files.readString(runner.store.path(s.id()).resolve("pass-1/stdout.log"));
        assertTrue(log.contains("server stopped"), log);
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "servers are stopped with SIGTERM")
    void stopsAfterATimeOrWhenAsked() throws Exception {
        int port = freePort();
        Session s = Trace.start(runner, env, cfg("name", "srv", "command", appCmd("server", String.valueOf(port)), "ready", "log",
                "ready_value", "listening on", "stop", "after-time", "stop_after_s", 1, "sources", List.of("tornado-profiler")), true);
        assertEquals(Session.COMPLETED, s.status(), s.message());
        assertTrue(s.message().contains("No TornadoVM profiler output"), s.message());  // no request, no task graph executed

        int port2 = freePort();
        Session m = Trace.start(runner, env, cfg("name", "srv", "command", appCmd("server", String.valueOf(port2)), "ready", "port",
                "ready_value", String.valueOf(port2), "stop", "manual", "sources", List.of("tornado-profiler")), false);
        for (int i = 0; i < 100; i++) {
            try {
                URI.create("http://127.0.0.1:" + port2 + "/work").toURL().openStream().readAllBytes();
                break;
            } catch (java.io.IOException e) {
                Thread.sleep(100);
            }
        }
        assertTrue(Trace.stop(runner, m.id()));
        Session done = await(runner, m);
        assertEquals(Session.COMPLETED, done.status(), done.message());
        assertEquals(1, done.summaries().get("tornado-profiler").get("executions").asInt());
    }

    @Test
    void failuresAreExplained() throws Exception {
        Session s = Trace.start(runner, env, cfg("name", "bad", "command", appCmd("program", "0"), "ready", "log",
                "ready_value", "never printed", "ready_timeout_s", 5), true);
        assertEquals(Session.FAILED, s.status());
        assertTrue(s.message().contains("exited") && s.message().contains("Last output: done"), s.message());
        Session missing = Trace.start(runner, env, cfg("name", "missing", "command", "definitely-not-a-command-xyz"), true);
        assertEquals(Session.FAILED, missing.status());
        assertTrue(missing.message().contains(Command.IS_WINDOWS ? "exited with code" : "Could not start"), missing.message());
    }

    @Test
    void collectFromAnApplicationStartedElsewhere() throws Exception {
        assumeTrue(python != null, "the stand-in application needs Python");
        Object[] r = Trace.prepareCollect(runner, env, "ide run", List.of("tornado-profiler", "tornado-bytecodes"));
        Session s = (Session) r[0];
        ObjectNode how = (ObjectNode) r[1];
        assertTrue(how.get("posix_shell").asText().startsWith("export JAVA_TOOL_OPTIONS="));
        assertTrue(how.get("needs_output").asBoolean());
        // the user runs the application with the shown settings, output redirected to the given file
        ProcessBuilder pb = new ProcessBuilder(python, DATA.resolve("fake_app.py").toString(), "program", "3")
                .redirectOutput(Path.of(how.get("output_file").asText()).toFile());
        pb.environment().put("JAVA_TOOL_OPTIONS", how.get("jvm_options").asText());
        assertEquals(0, pb.start().waitFor());
        Session done = Trace.finishCollect(runner, env, s.id());
        assertEquals(Session.COMPLETED, done.status(), done.message());
        assertEquals(3, done.summaries().get("tornado-profiler").get("executions").asInt());
        assertEquals(9, done.summaries().get("tornado-bytecodes").get("metrics").get("executions").asInt());
        assertThrows(IllegalArgumentException.class, () -> Trace.finishCollect(runner, env, s.id()));  // already collected
    }

    @Test
    void aCraftedOutputFolderIsRefused() throws Exception {
        Object[] r = Trace.prepareCollect(runner, env, "crafted", List.of("tornado-profiler"));
        Session s = (Session) r[0];
        s.config().put("out_dir", tmp.toString());  // session.json can be edited: never move files out of other folders
        runner.store.save(s);
        assertThrows(IllegalArgumentException.class, () -> Trace.finishCollect(runner, env, s.id()));
    }

    @Test
    void jvmCommandVariants() {
        String text = "123:\nVM Arguments:\njvm_args: -Dproxy=1 -Xmx8g --add-modules ALL-SYSTEM -Dtornado.profiler=True "
                + "-XX:StartFlightRecording=name=x\njava_command: org.beehive.jitllm.server.OpenAIServer --model /m.gguf "
                + "--host 127.0.0.1 --port 8080 --gpu --ui --open\njava_class_path (initial): /a.jar:/b.jar\n";
        Map<String, String> props = Attach.parseProperties("#comment\njava.home=/opt/jdk-21\nuser.dir=/work/jitllm\n");
        ObjectNode info = Attach.buildJvmCommand(Attach.parseCommandLine(text), props, Map.of("JAVA_TOOL_OPTIONS", "-Dproxy=1"), false);
        // env-provided (-Dproxy=1) and previously injected profiler/JFR options are dropped
        assertEquals(List.of(Path.of("/opt/jdk-21", "bin", "java").toString(), "-Xmx8g", "--add-modules", "ALL-SYSTEM", "-cp", "/a.jar:/b.jar",
                "org.beehive.jitllm.server.OpenAIServer", "--model", "/m.gguf", "--host", "127.0.0.1", "--port", "8080", "--gpu", "--ui",
                "--open"), Json.strings(info.get("argv")));
        assertEquals("http://127.0.0.1:8080/", info.get("ready_url").asText());
        assertEquals("/work/jitllm", info.get("working_dir").asText());
        assertEquals("OpenAIServer", info.get("name").asText());
        assertTrue(Json.strings(info.get("notes")).stream().anyMatch(n -> n.contains("--open")));
        ObjectNode jar = Attach.buildJvmCommand(Map.of("jvm_args", "", "java_command", "app.jar serve", "class_path", "app.jar"), Map.of(), Map.of(), false);
        assertEquals(List.of("-jar", "app.jar", "serve"), Json.strings(jar.get("argv")).subList(1, 4));
        ObjectNode mod = Attach.buildJvmCommand(Map.of("jvm_args", "--module-path /m", "java_command", "demo/demo.Main 1", "class_path", ""),
                Map.of("jdk.module.main", "demo"), Map.of(), false);
        assertEquals(List.of("--module-path", "/m", "-m", "demo/demo.Main", "1"), Json.strings(mod.get("argv")).subList(1, 6));
        assertThrows(IllegalArgumentException.class,
                () -> Attach.buildJvmCommand(Map.of("jvm_args", "", "java_command", "", "class_path", ""), Map.of(), Map.of(), false));
    }

    @Test
    void theParentPidIsDropped() {
        ObjectNode info = Attach.buildJvmCommand(Map.of("jvm_args", "", "java_command", "a.Server --parent-pid 4242 --port 11435",
                        "class_path", "/Applications/jitLLM Desktop.app/Contents/Resources/runtime/lib/x.jar"),
                Map.of("java.home", "/Applications/jitLLM Desktop.app/Contents/Resources/runtime"), Map.of(), false);
        List<String> argv = Json.strings(info.get("argv"));
        assertFalse(argv.contains("--parent-pid"));
        assertEquals(List.of("--port", "11435"), argv.subList(argv.size() - 2, argv.size()));
        assertTrue(Json.strings(info.get("notes")).stream().anyMatch(n -> n.contains("parent")));
        assertEquals("http://127.0.0.1:11435/", info.get("ready_url").asText());
        if (!Command.IS_WINDOWS) {
            assertTrue(info.get("command").asText().contains("'/Applications/jitLLM Desktop.app/Contents/Resources/runtime/bin/java'"));
        }
    }

    @Test
    void jcmdListSkipsJcmdItself() {
        List<Attach.Jvm> jvms = Attach.parseJcmdList("4242 org.beehive.App --port 1\n77 jdk.jcmd/sun.tools.jcmd.JCmd -l\n9 \n"
                + "13 uk.ac.manchester.tornado.Demo\n");
        assertEquals(3, jvms.size());
        assertEquals("(unknown main class)", jvms.get(1).main());
        assertTrue(jvms.get(2).tornado() && !jvms.get(0).tornado());
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "POSIX shell syntax")
    void commandsAreSplitLikeAShell() {
        String home = System.getProperty("user.home");
        Object[] r = Trace.splitCommand("JITLLM_KEEP_ALIVE=5m A=~/x java -cp '/Applications/jitLLM Desktop.app/lib/*' Main --models-dir ~/.jitllm/models");
        assertEquals(new LinkedHashMap<>(Map.of("JITLLM_KEEP_ALIVE", "5m", "A", home + "/x")), new HashMap<>((Map<?, ?>) r[1]));
        assertEquals(List.of("java", "-cp", "/Applications/jitLLM Desktop.app/lib/*", "Main", "--models-dir", home + "/.jitllm/models"), r[0]);
        assertThrows(IllegalArgumentException.class, () -> Trace.splitCommand("ONLY=1"));
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "POSIX command syntax")
    void anEnvironmentAssignmentBeforeTheCommand() throws Exception {
        Session s = Trace.start(runner, env, cfg("name", "env", "command", "TORNADO_PERF_TEST_VAR=hello " + appCmd("program", "1"),
                "sources", List.of("tornado-profiler")), true);
        assertEquals(Session.COMPLETED, s.status(), s.message());
    }

    @Test
    void aPortInUseIsReported() throws Exception {
        HttpServer busy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        busy.createContext("/", x -> { x.sendResponseHeaders(200, -1); x.close(); });
        busy.start();
        int port = busy.getAddress().getPort();
        try {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Trace.start(runner, env, cfg("name", "dup",
                    "command", "x", "ready", "url", "ready_value", "http://127.0.0.1:" + port + "/", "workload", "true", "stop", "after-workload"), false));
            assertTrue(e.getMessage().contains("already answering"));
        } finally {
            busy.stop(0);
        }
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "servers are stopped with SIGTERM")
    void aFailedWorkloadIsReported() throws Exception {
        int port = freePort();
        Session s = Trace.start(runner, env, cfg("name", "wl", "command", appCmd("server", String.valueOf(port)), "ready", "port",
                "ready_value", String.valueOf(port), "workload", "exit 7", "stop", "after-workload", "sources", List.of("tornado-profiler")), true);
        assertTrue(s.message().contains("workload exited with code 7"), s.message());
    }

    @Test
    void anApplicationFailingOnItsOwnFails() throws Exception {
        assumeTrue(python != null, "needs Python");
        Path script = tmp.resolve("fail.py");
        Files.writeString(script, "import sys\nprint('java.net.BindException: Address already in use')\nsys.exit(1)\n");
        List<String> argv = List.of(python, script.toString());
        String cmd = Command.IS_WINDOWS ? String.join(" ", argv.stream().map(a -> "\"" + a + "\"").toList()) : Shell.join(argv);
        Session s = Trace.start(runner, env, cfg("name", "bind", "command", cmd, "stop", "manual", "sources", List.of("tornado-profiler")), true);
        assertEquals(Session.FAILED, s.status());
        assertTrue(s.message().contains("exited with code 1") && s.message().contains("Address already in use"), s.message());
    }

    @Test
    void theJdkOfTheCommand() {
        if (!Command.IS_WINDOWS) {
            assertEquals("jdk-27.jdk (from the command)",
                    Trace.commandJdk("/Users/t/Library/Java/JavaVirtualMachines/jdk-27.jdk/Contents/Home/bin/java -cp x Main"));
        }
        assertEquals("", Trace.commandJdk("./start-server.sh"));
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "stops with SIGTERM")
    void aRealJvmIsCopiedFromItsCommandAndTracedWithJfr() throws Exception {
        // javac of the same JDK that runs it: a newer javac on PATH (several JDKs, e.g. on a Mac) makes class files that
        // this java cannot load
        Path javac = Path.of(env.jdk.java()).resolveSibling(Command.IS_WINDOWS ? "javac.exe" : "javac");
        assumeTrue(Files.isExecutable(javac) && !env.jdk.jcmd().isEmpty(), "needs a JDK");
        Path classes = tmp.resolve("classes");
        assertEquals(0, new ProcessBuilder(javac.toString(), "-d", classes.toString(), DATA.resolve("Busy.java").toString()).inheritIO().start().waitFor());
        Process p = new ProcessBuilder(env.jdk.java(), "-Xmx128m", "-cp", "classes", "Busy", "60000", "--port", "8099").directory(tmp.toFile()).start();
        ObjectNode info;
        try (BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String first = in.readLine();
            assertEquals("busy started", first != null ? first.strip()
                    : "(no output; exit code " + p.waitFor() + ") " + new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
            assertTrue(Attach.listJvms(env).stream().anyMatch(j -> j.pid() == p.pid() && j.main().startsWith("Busy")));
            info = Attach.jvmCommand(env, p.pid());
            Session attached = Attach.start(runner, env, p.pid(), "Busy 60000", List.of("jfr"), 2, "", true);
            assertEquals(Session.COMPLETED, attached.status(), attached.message());
            assertTrue(attached.summaries().get("jfr").get("metrics").get("busy_samples").asInt() > 0, attached.summaries().toString());
        } finally {
            p.destroyForcibly();
        }
        List<String> argv = Json.strings(info.get("argv"));
        assertTrue(argv.contains("-Xmx128m"));
        assertEquals(List.of("60000", "--port", "8099"), argv.subList(argv.size() - 3, argv.size()));
        assertEquals(tmp.toRealPath().toString(), Path.of(info.get("working_dir").asText()).toRealPath().toString());
        assertTrue(info.get("ready_url").asText().endsWith(":8099/"));
        Session s = Trace.start(runner, env, cfg("name", info.get("name").asText(), "command", info.get("command").asText(),
                "working_dir", info.get("working_dir").asText(), "stop", "after-time", "stop_after_s", 2, "sources", List.of("jfr")), true);
        assertEquals(Session.COMPLETED, s.status(), s.message());
        JsonNode methods = s.summaries().get("jfr").get("app_methods");
        assertNotNull(methods);
        boolean busy = false;
        for (JsonNode m : methods) if (m.get("method").asText().startsWith("Busy.")) busy = true;
        assertTrue(busy, methods.toString());
    }
}
