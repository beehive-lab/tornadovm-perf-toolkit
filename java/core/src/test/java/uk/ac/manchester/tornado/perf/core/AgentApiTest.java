// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The agent API of the Java edition (as tests/test_agent_api.py), against the stand-in TornadoVM launcher. */
class AgentApiTest {
    @TempDir
    Path tmp;
    Path work, app;
    AgentApi api;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Command.which("python3").isPresent() || Command.which("python").isPresent(), "the fake launcher needs Python");
        Path bin = Files.createDirectories(tmp.resolve("sdk/bin"));
        for (String f : List.of("devices_mixed.txt", "bytecodes.txt")) Files.copy(RunnerTest.DATA.resolve(f), bin.resolve(f));
        Files.copy(RunnerTest.DATA.resolve("fake_tornado.py"), bin.resolve("tornado.py"));
        work = Files.createDirectories(tmp.resolve("work"));
        app = Files.createDirectories(work.resolve("app"));
        Settings s = new Settings();
        s.tornadoSdk = tmp.resolve("sdk").toString();
        s.sessionsDir = tmp.resolve("sessions").toString();
        api = new AgentApi(s, AgentPolicy.load(null, null, List.of(work.toString()), null, false, null), false);
    }

    @AfterEach
    void tearDown() {
        if (api != null) api.shutdown(15_000);
    }

    ObjectNode program(Object... extra) {
        ObjectNode o = AgentApi.args(extra);
        o.putObject("app").put("classpath", app.toString()).put("main_class", "demo.Main");
        o.set("tasks", Json.toArray(List.of("compute.mxm")));
        return o;
    }

    ObjectNode call(String tool, ObjectNode args) {
        return api.call(tool, args, null, null);
    }

    ObjectNode error(String tool, ObjectNode args) {
        return assertThrows(AgentError.class, () -> call(tool, args)).toJson();
    }

    @Test
    void everyToolIsServed() {
        for (JsonNode t : AgentApi.toolDefinitions()) {
            AgentError e = assertThrows(AgentError.class, () -> call(t.get("name").asText(), AgentApi.args("no_such_argument", 1)));
            assertNotEquals("unknown-tool", e.code, t.get("name").asText());
        }
        assertEquals("unknown-tool", error("frobnicate", Json.object()).get("code").asText());
    }

    @Test
    void environmentIsCompact() {
        ObjectNode env = call("environment", Json.object());
        assertEquals(1, env.get("agent_api").asInt());
        List<String> keys = new ArrayList<>();
        env.get("targets").forEach(t -> keys.add(t.get("key").asText()));
        assertTrue(keys.contains("ptx:2:0") && keys.get(keys.size() - 1).equals("java"), keys.toString());
        assertTrue(Json.compact(env).length() < 4000);
        ObjectNode goals = call("goals", Json.object());
        goals.get("goals").forEach(g -> { if (g.get("id").asText().equals("size")) assertEquals("sweep", g.get("kind").asText()); });
    }

    @Test
    void errorsSayWhatToDo() {
        ObjectNode e = error("start_profile", program("targets", List.of("cuda:9:9")));
        assertEquals("unknown-target", e.get("code").asText());
        assertTrue(Json.strings(e.get("valid")).contains("ptx:2:0"));
        e = error("start_profile", program("targets", List.of("ptx:2:0"), "goal", "devices", "kind", "run"));
        assertEquals("goal-needs-kind", e.get("code").asText());
        assertEquals("compare", e.at("/fix/arguments/kind").asText());
        assertEquals("unknown-goal", error("start_profile", program("targets", List.of("ptx:2:0"), "goal", "fast")).get("code").asText());
        e = error("start_profile", program("targets", List.of("ptx:2:0"), "colour", "red"));
        assertEquals("invalid-argument", e.get("code").asText());
        assertTrue(Json.strings(e.get("valid")).contains("goal"));
        assertEquals("app-missing", error("start_profile", AgentApi.args("targets", List.of("ptx:2:0"))).get("code").asText());
        e = error("start_profile", program("targets", List.of("ptx:2:0"), "kind", "sweep", "sweep", AgentApi.args("values", "64,128")));
        assertTrue(e.get("message").asText().contains("{size}"), e.toString());
        assertEquals("unknown-session", error("job_status", AgentApi.args("session", "../../etc")).get("code").asText());
        assertEquals("invalid-argument", error("job_status", AgentApi.args("session", 3)).get("code").asText());
    }

    @Test
    void thePolicyLimitsWhatRuns() throws Exception {
        ObjectNode e = error("start_profile", AgentApi.args("app", AgentApi.args("classpath", tmp.resolve("elsewhere").toString(), "main_class", "M"),
                "targets", List.of("ptx:2:0")));
        assertEquals("policy-denied", e.get("code").asText());
        assertEquals("policy-denied", error("start_profile", program("targets", List.of("ptx:2:0"), "jvm_options", List.of("-javaagent:/x.jar")))
                .get("code").asText());
        assertEquals("limit-exceeded", error("start_profile", program("targets", List.of("ptx:2:0"), "repeat", 61)).get("code").asText());
        AgentApi closed = new AgentApi(api.settings, AgentPolicy.load(null, work.toString(), null, null, true, null), false);
        e = assertThrows(AgentError.class, () -> closed.call("start_profile", program("targets", List.of("ptx:2:0")), null, null)).toJson();
        assertEquals("policy-denied", e.get("code").asText());
        assertTrue(e.get("hint").asText().contains("project create"));
        assertEquals(List.of(AgentPolicy.real(work).toString()), AgentPolicy.load(null, work.toString(), null, null, false, null).allowedRoots);
        // a session recorded elsewhere (an imported zip) is never re-run through the agent API
        ObjectNode done = call("start_profile", program("targets", List.of("ptx:2:0"), "repeat", 1, "wait_s", 30));
        Path zip = tmp.resolve("s.zip");
        api.sessions.exportZip(done.get("session").asText(), zip, "", List.of());
        Settings other = new Settings();
        other.tornadoSdk = api.settings.tornadoSdk;
        other.sessionsDir = tmp.resolve("other").toString();
        AgentApi foreign = new AgentApi(other, api.policy, false);
        Session imported = foreign.sessions.importZip(zip, false);
        e = assertThrows(AgentError.class, () -> foreign.call("rerun", AgentApi.args("session", imported.id()), null, null)).toJson();
        assertEquals("untrusted-session", e.get("code").asText());
    }

    @Test
    void aDryRunShowsTheCommandAndRunsNothing() {
        ObjectNode plan = call("start_profile", program("repeat", 2, "warmup", 1, "targets", List.of("ptx:2:0", "java"), "goal", "devices", "dry_run", true));
        assertEquals("compare", plan.get("kind").asText());
        assertEquals(6, plan.get("launches").asInt());
        assertTrue(plan.get("equivalent_command").asText().startsWith("tornado-perf compare --target ptx:2:0 --target java --goal devices"),
                plan.get("equivalent_command").asText());
        assertEquals(0, call("sessions", Json.object()).get("sessions").size());
    }

    @Test
    void longRunsReportProgressAndCanBeCancelled() {
        ObjectNode slow = program("args", List.of("--size", "300000"), "repeat", 3);
        slow.set("targets", Json.toArray(List.of("ptx:2:0")));
        slow.put("wait_s", 0);
        ObjectNode started = call("start_profile", slow);
        String sid = started.get("session").asText();
        assertEquals("running", started.get("status").asText());
        assertEquals(3, started.at("/progress/total").asInt());
        ObjectNode busy = error("start_profile", slow);
        assertEquals("busy", busy.get("code").asText());
        assertTrue(busy.get("retryable").asBoolean());
        assertEquals("not-finished", error("findings", AgentApi.args("session", sid)).get("code").asText());
        List<String> seen = new ArrayList<>();
        AtomicBoolean stop = new AtomicBoolean();
        new Thread(() -> {
            AgentApi.sleep(600);
            stop.set(true);
        }).start();
        ObjectNode status = api.call("job_status", AgentApi.args("session", sid, "wait_s", 10), (d, t, m) -> seen.add(m + "/" + t), stop::get);
        assertEquals("running", status.get("status").asText());
        assertFalse(seen.isEmpty());
        assertEquals("cancelled", call("cancel", AgentApi.args("session", sid)).get("status").asText());
        ObjectNode last = call("job_status", AgentApi.args("session", sid));
        assertEquals("cancelled", last.get("status").asText());
    }

    @Test
    void findingsNextActionsRerunAndDiff() {
        ObjectNode first = call("start_profile", program("args", List.of("--heavy-transfers", "--extra-ms", "250"), "targets", List.of("ptx:2:0"),
                "goal", "quick", "wait_s", 30));
        assertEquals("completed", first.get("status").asText(), first.toString());
        assertEquals("transfers-dominate", first.at("/findings/0/id").asText());
        String sid = first.get("session").asText();
        List<String> tools = new ArrayList<>();
        first.get("next_actions").forEach(a -> tools.add(a.get("tool").asText() + ":" + a.at("/arguments/goal").asText("")));
        assertTrue(tools.contains("start_profile:breakdown") && tools.contains("rerun:"), tools.toString());
        ObjectNode full = call("findings", AgentApi.args("session", sid, "finding", "transfers-dominate"));
        assertTrue(full.at("/finding/prompt_context").asText().contains("demo.MatMul.matrixMultiplication"));
        ObjectNode after = call("rerun", AgentApi.args("session", sid, "changes", AgentApi.args("args", List.of()), "wait_s", 30));
        JsonNode d = after.get("diff");
        assertEquals("rerun_of", d.get("against").asText());
        assertEquals(sid, d.get("before").asText());
        assertTrue(d.get("significant").asBoolean() && d.get("wall_change").asDouble() < -0.3, d.toString());
        assertTrue(d.at("/test/p_value").asDouble() < 0.05);
        after.get("findings").forEach(f -> assertNotEquals("transfers-dominate", f.get("id").asText()));
        assertEquals(sid, call("diff", AgentApi.args("after", after.get("session").asText())).at("/diff/before").asText());
        assertEquals(sid, call("baseline", AgentApi.args("session", sid, "action", "set")).get("baseline").asText());
        assertEquals("baseline", call("diff", AgentApi.args("after", after.get("session").asText())).at("/diff/against").asText());
    }

    @Test
    void compareAndSweep() {
        ObjectNode comp = call("start_profile", program("targets", List.of("ptx:2:0", "opencl:1:1", "java"), "goal", "devices", "repeat", 1,
                "wait_s", 60));
        assertEquals(3, comp.at("/comparison/rows").size());
        ObjectNode sweep = call("start_profile", AgentApi.args("from_session", comp.get("session").asText(), "kind", "sweep", "goal", "size",
                "targets", List.of("java", "ptx:2:0"), "args", List.of("--size", "{size}"), "baseline_args", List.of("--sequential"),
                "sweep", AgentApi.args("values", List.of("64", "1024")), "wait_s", 60));
        assertEquals("1024", sweep.at("/sweep/crossover/accelerator_beats_java/value").asText(), sweep.toString());
        assertEquals("java", sweep.at("/sweep/rows/0/fastest").asText());
        assertEquals("ptx:2:0", sweep.at("/sweep/rows/1/fastest").asText());
    }

    @Test
    void aSweepComparesVariantsTheProgramSelectsWithAnArgument() throws Exception {
        ObjectNode sweep = call("start_profile", program("kind", "sweep", "targets", List.of("ptx:2:0"),
                "args", List.of("--kernel={kernel}", "--size", "512"),
                "sweep", AgentApi.args("param", "kernel", "values", List.of("simd", "tiled")), "wait_s", 60));
        assertEquals("completed", sweep.path("status").asText(), sweep.toString());
        assertEquals("simd", sweep.at("/sweep/rows/0/value").asText());
        assertEquals("tiled", sweep.at("/sweep/rows/1/value").asText());
        assertEquals("ptx:2:0", sweep.at("/sweep/rows/1/fastest").asText());
        assertFalse(sweep.at("/sweep/rows/0/sessions/ptx:2:0").asText().isEmpty());
        assertTrue(sweep.at("/sweep/rows/0/kernel_ms").path("ptx:2:0").asDouble() > 0, sweep.toString());
        // a run goal in a sweep: every value is profiled with its tools (here the generated kernels)
        ObjectNode kernels = call("start_profile", program("kind", "sweep", "goal", "kernels", "targets", List.of("ptx:2:0"),
                "args", List.of("--kernel={kernel}"), "repeat", 1,
                "sweep", AgentApi.args("param", "kernel", "values", List.of("simd", "tiled")), "wait_s", 60));
        assertEquals("completed", kernels.path("status").asText(), kernels.toString());
        String point = kernels.at("/sweep/rows/0/sessions").path("ptx:2:0").asText();
        assertTrue(api.sessions.get(point).tools().contains("tornado-kernels"));
    }

    @Test
    void perDeviceLocksLetAnAgentMeasureOnAFreeDevice() throws Exception {
        System.setProperty("tornado.perf.lockScope", "device");
        MeasureLock other = new MeasureLock(api.sessions.root(), "opencl:1:0");
        assertTrue(other.acquire("someone-else", false, null, () -> true));
        try {
            assertEquals("busy", error("start_profile", program("targets", List.of("opencl:1:0"))).path("code").asText());
            ObjectNode done = call("start_profile", program("targets", List.of("ptx:2:0"), "repeat", 1, "wait_s", 30));
            assertEquals("completed", done.path("status").asText(), done.toString());
            assertEquals("opencl-1-0", api.sessions.get(done.get("session").asText()).json().at("/environment/concurrent/0/device").asText());
            AgentError busy = assertThrows(AgentError.class, () -> api.checkBusy(api.allDevices())); // an app recording may use any device
            assertEquals("busy", busy.toJson().path("code").asText());
        } finally {
            other.release();
            System.clearProperty("tornado.perf.lockScope");
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void theAgentSeesTheGpuStateAndThrottling() {
        System.setProperty("tornado.perf.nvidiaSmi", RunnerTest.DATA.resolve("fake_nvidia_smi.py").toString());
        try {
            ObjectNode done = call("start_profile", program("targets", List.of("ptx:2:0"), "repeat", 1, "wait_s", 30));
            assertEquals(1492.0, done.at("/gpu/sm_clock_mhz").asDouble(), done.toString());
            assertTrue(done.at("/gpu/throttled_s/sw_thermal").asDouble() >= 0.5, done.toString());
            assertEquals(1492.0, done.at("/gpu/busy_sm_clock_mhz").asDouble());
            assertTrue(done.at("/gpu/note").asText().startsWith("Held back while busy (thermal slowdown "), done.toString());
            assertTrue(!done.path("warnings").toString().contains("held back")); // a state, not a warning
        } finally {
            System.clearProperty("tornado.perf.nvidiaSmi");
        }
    }

    @Test
    void toolOptionsThroughTheAgent() throws Exception {
        ObjectNode done = call("start_profile", program("targets", List.of("ptx:2:0"), "repeat", 1, "wait_s", 30,
                "tool_options", AgentApi.args("nsight-systems", AgentApi.args("trace", "cuda,nvtx,osrt"))));
        assertEquals("{\"nsight-systems\":{\"trace\":\"cuda,nvtx,osrt\"}}",
                api.sessions.get(done.get("session").asText()).config().get("tool_options").toString());
        ObjectNode err = error("start_profile", program("targets", List.of("ptx:2:0"),
                "tool_options", AgentApi.args("async-profiler", AgentApi.args("event", "cpu,file=/etc/passwd"))));
        assertEquals("invalid-argument", err.path("code").asText());
        assertTrue(err.path("valid").toString().contains("async-profiler.event"), err.toString());
        ObjectNode again = call("rerun", AgentApi.args("session", done.get("session").asText(), "wait_s", 30,
                "changes", AgentApi.args("tool_options", AgentApi.args("jfr", AgentApi.args("settings", "default")))));
        JsonNode opts = api.sessions.get(again.get("session").asText()).config().get("tool_options");
        assertEquals("cuda,nvtx,osrt", opts.at("/nsight-systems/trace").asText());
        assertEquals("default", opts.at("/jfr/settings").asText());
    }

    @Test
    void toolOptionsAreCheckedAndBecomeArguments() {
        JsonNode ok = ToolOptions.check(Json.parse("{\"nsight-systems\": {\"trace\": \"cuda,nvtx,osrt\"}, \"jfr\": {\"settings\": \"default\"}}"));
        assertEquals(List.of("--tool-option=jfr.settings=default", "--tool-option=nsight-systems.trace=cuda,nvtx,osrt"), ToolOptions.toArguments(ok));
        for (String bad : List.of("{\"jfr\": {\"settings\": \"profile,filename=/tmp/x\"}}", "{\"nope\": {\"key\": \"1\"}}")) {
            assertThrows(IllegalArgumentException.class, () -> ToolOptions.check(Json.parse(bad)), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> ToolOptions.parse("trace"));
    }

    @Test
    void statistics() {
        assertEquals(0.75, AgentStats.tCdf(1.0, 1), 1e-9);
        assertEquals(0.5 + 1.5 / (2 * Math.sqrt(2 + 1.5 * 1.5)), AgentStats.tCdf(1.5, 2), 1e-9);
        double[] w = AgentStats.welch(List.of(1.0, 2.0, 3.0), List.of(4.0, 5.0, 6.0));
        assertEquals(3.6742, w[0], 1e-3);
        assertEquals(0.0213, w[2], 5e-4);
        ObjectNode clear = AgentStats.compareTimes(List.of(1.0, 1.02, 0.98), List.of(0.5, 0.51, 0.49), 0.03, 0.05);
        assertTrue(clear.get("significant").asBoolean());
        ObjectNode noisy = AgentStats.compareTimes(List.of(1.0, 1.3, 0.8), List.of(0.95, 1.25, 0.85), 0.03, 0.05);
        assertFalse(noisy.get("significant").asBoolean());
        assertTrue(AgentStats.compareTimes(List.of(1.0), List.of(0.5), 0.03, 0.05).get("significant").isNull());
    }

    static final String MATMUL = """
            package demo;

            public class MatMul {
                public static void matrixMultiplication(DoubleArray a, DoubleArray b, DoubleArray c, int n) {
                    for (@Parallel int i = 0; i < n; i++) {
                        double sum = 0;
                        c.set(i, sum);
                    }
                }

                public static void main(String[] args) {
                    for (int it = 0; it < 10; it++) {
                        TaskGraph tg = new TaskGraph("compute")
                            .transferToDevice(DataTransferMode.EVERY_EXECUTION, a, b)
                            .task("mxm", MatMul::matrixMultiplication, a, b, c, n)
                            .transferToHost(DataTransferMode.EVERY_EXECUTION, c);
                        TornadoExecutionPlan plan = new TornadoExecutionPlan(tg.snapshot());
                        plan.execute();
                    }
                }
            }
            """;

    @Test
    void codeHintsPointAtTheLines() throws Exception {
        Path src = Files.createDirectories(work.resolve("src/main/java/demo"));
        Files.writeString(src.resolve("MatMul.java"), MATMUL);
        ObjectNode first = call("start_profile", program("args", List.of("--heavy-transfers"), "targets", List.of("ptx:2:0"), "repeat", 1, "wait_s", 30));
        ObjectNode detail = call("findings", AgentApi.args("session", first.get("session").asText(), "finding", "transfers-dominate",
                "sources", work.toString()));
        JsonNode edits = detail.at("/code/edits");
        assertEquals(2, edits.size(), detail.toString());
        assertEquals("src/main/java/demo/MatMul.java", edits.get(0).get("file").asText());
        assertEquals(14, edits.get(0).get("line").asInt());
        assertEquals(16, edits.get(1).get("line").asInt());
        assertTrue(edits.get(0).get("suggested").asText().contains("FIRST_EXECUTION, a, b)"));
        assertTrue(edits.get(1).get("suggested").asText().contains("UNDER_DEMAND"));
        assertEquals(4, detail.at("/code/kernels/0/line").asInt());
        ObjectNode fp = AgentHints.codeHints(Json.parse("{\"id\": \"fp64-on-gpu\", \"tasks\": [{\"method\": \"demo.MatMul.matrixMultiplication\"}]}"),
                List.of(work));
        assertEquals(List.of(4, 6), List.of(fp.at("/edits/0/line").asInt(), fp.at("/edits/1/line").asInt()));
        ObjectNode rebuilt = AgentHints.codeHints(Json.parse("{\"id\": \"plan-rebuilt\"}"), List.of(work));
        assertEquals("inside a loop", rebuilt.at("/edits/0/when").asText());
        assertEquals("policy-denied", error("findings", AgentApi.args("session", first.get("session").asText(), "finding", "transfers-dominate",
                "sources", "/etc")).get("code").asText());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void buildBeforeRerun() throws Exception {
        Path folder = Files.createDirectories(work.resolve("matmul/src"));
        Path project = folder.getParent();
        Files.writeString(project.resolve("pom.xml"), "<project/>");
        Path mvnw = project.resolve("mvnw");
        Files.writeString(mvnw, """
                #!/bin/sh
                if grep -q SYNTAX src/demo.flags; then
                  echo "[ERROR] /p/src/main/java/demo/MatMul.java:[12,5] ';' expected"
                  exit 1
                fi
                mkdir -p target/classes && cp src/demo.flags target/classes/demo.flags
                """);
        assertTrue(mvnw.toFile().setExecutable(true));
        Files.writeString(folder.resolve("demo.flags"), "--heavy-transfers --extra-ms 250\n");
        ObjectNode p = Projects.detect(project, false);
        ((ObjectNode) p.get("config")).put("main_class", "demo.Main").set("device_tasks", Json.toArray(List.of("compute.mxm")));
        p = api.projects.save(p);
        String pid = p.get("id").asText();
        ObjectNode first = call("start_profile", AgentApi.args("project", pid, "targets", List.of("ptx:2:0"), "build", true, "wait_s", 30));
        assertTrue(first.at("/build/command").asText().endsWith("-DskipTests compile"), first.toString());
        assertEquals("transfers-dominate", first.at("/findings/0/id").asText());
        Files.writeString(folder.resolve("demo.flags"), "SYNTAX\n");
        ObjectNode e = error("rerun", AgentApi.args("session", first.get("session").asText(), "build", true));
        assertEquals("build-failed", e.get("code").asText());
        assertTrue(e.at("/details/problems/0").asText().contains("';' expected"));
        Files.writeString(folder.resolve("demo.flags"), "\n");
        ObjectNode after = call("rerun", AgentApi.args("session", first.get("session").asText(), "build", true, "wait_s", 30));
        assertTrue(after.at("/diff/wall_change").asDouble() < -0.3, after.toString());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void recordAnAppWithItsRecipe() throws Exception {
        String home = System.getProperty("user.home");
        System.setProperty("user.home", tmp.toString());
        try {
            Path jitllm = Files.createDirectories(tmp.resolve("repositories/jitLLM"));
            Path launcher = jitllm.resolve("jitllm");
            String python = Command.which("python3").or(() -> Command.which("python")).orElseThrow().toString();
            Files.writeString(launcher, "#!/bin/sh\nexec " + Shell.quote(python) + " " + Shell.quote(AppsParityTest.FAKE.toString()) + " \"$@\"\n");
            assertTrue(launcher.toFile().setExecutable(true));
            Files.createDirectories(tmp.resolve("models"));
            Files.write(tmp.resolve("models/small.gguf"), new byte[10]);
            JsonNode listed = call("apps", Json.object()).get("apps").get(0);
            assertEquals("jitllm", listed.get("id").asText());
            assertEquals(0, listed.get("problems").size(), listed.toString());
            Path elsewhere = Files.createDirectories(tmp.resolve("elsewhere"));
            assertEquals("policy-denied", error("record_app", AgentApi.args("app", "jitllm", "settings", AgentApi.args("home", elsewhere.toString())))
                    .get("code").asText());
            assertEquals("invalid-argument", error("record_app", AgentApi.args("app", "jitllm", "settings", AgentApi.args("colour", "x")))
                    .get("code").asText());
            ObjectNode plan = call("record_app", AgentApi.args("app", "jitllm", "settings", AgentApi.args("max_new_tokens", 5), "dry_run", true));
            assertEquals(launcher.toString(), plan.at("/argv/0").asText());
            ObjectNode first = call("record_app", AgentApi.args("app", "jitllm", "settings", AgentApi.args("max_new_tokens", 5, "prompt", "one two"),
                    "wait_s", 30));
            assertEquals("completed", first.get("status").asText(), first.toString());
            assertEquals("trace", first.get("kind").asText());
            boolean decode = false;
            for (JsonNode p : first.at("/app/phases")) if (p.get("phase").asText().equals("decode") && p.get("steps").asInt() == 5) decode = true;
            assertTrue(decode, first.toString());
            ObjectNode again = call("rerun", AgentApi.args("session", first.get("session").asText(), "wait_s", 30));
            assertEquals("completed", again.get("status").asText());
            assertEquals(first.get("session").asText(), again.at("/diff/before").asText());
        } finally {
            System.setProperty("user.home", home);
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void runOnAnAllowedRemoteHost() throws Exception {
        assumeTrue(Command.which("bash").isPresent() && Command.which("tar").isPresent(), "the stand-in ssh uses bash and tar");
        String python = Command.which("python3").or(() -> Command.which("python")).orElseThrow().toString();
        Path src = MeasureLockTest.PY_SRC;
        Command.Result probe = Command.run(List.of("env", "PYTHONPATH=" + src, python, "-c", "import tornado_perf_core.cli"));
        assumeTrue(probe.ok(), "the server side runs the Python edition: " + probe.output());
        Path fakeSsh = tmp.resolve("ssh");
        Files.writeString(fakeSsh, "#!/bin/sh\nexec " + Shell.quote(python) + " " + Shell.quote(RunnerTest.DATA.resolve("fake_ssh.py").toString()) + " \"$@\"\n");
        assertTrue(fakeSsh.toFile().setExecutable(true));
        String before = Remote.ssh;
        Remote.ssh = fakeSsh.toString();
        try {
            Path server = tmp.resolve("server.json");
            Files.writeString(server, "{\"sessions_dir\": " + Json.compact(tmp.resolve("server-sessions").toString()) + "}");
            api.settings.remoteCommand = Shell.join(List.of("env", "PYTHONPATH=" + src, python, "-m", "tornado_perf_core.cli", "--settings",
                    server.toString(), "--tornado-sdk", api.settings.tornadoSdk));
            assertEquals("policy-denied", error("environment", AgentApi.args("host", "me@gpu")).get("code").asText());
            api.policy.remoteHosts.add("me@gpu");
            List<String> keys = new ArrayList<>();
            call("environment", AgentApi.args("host", "me@gpu")).get("targets").forEach(t -> keys.add(t.get("key").asText()));
            assertTrue(keys.contains("ptx:2:0"), keys.toString());
            assertEquals("policy-denied", error("start_profile", AgentApi.args("host", "me@gpu", "app", AgentApi.args("classpath", "/x", "main_class", "M"),
                    "targets", List.of("ptx:2:0"))).get("code").asText());
            ObjectNode project = Json.object();
            project.put("id", "mm").put("name", "mm").put("source", "manual").put("folder", "").put("created", "");
            project.putObject("config").put("main_class", "demo.Main").put("classpath", "a")
                    .set("app_args", Json.toArray(List.of("--heavy-transfers")));
            ((ObjectNode) project.get("config")).set("device_tasks", Json.toArray(List.of("compute.mxm")));
            new Projects(tmp.resolve("projects")).save(project);
            assertEquals("mm", call("projects", AgentApi.args("host", "me@gpu")).at("/projects/0/id").asText());
            ObjectNode started = call("start_profile", AgentApi.args("host", "me@gpu", "project", "mm", "targets", List.of("ptx:2:0"), "wait_s", 0));
            assertTrue(started.get("session").asText().startsWith("remote-"));
            ObjectNode done = call("job_status", AgentApi.args("session", started.get("session").asText(), "wait_s", 60));
            assertEquals("completed", done.get("status").asText(), done.toString());
            assertEquals("me@gpu", done.at("/remote/host").asText());
            assertEquals(3, done.get("repetitions").asInt());
            assertEquals("transfers-dominate", done.at("/findings/0/id").asText());
            boolean onHost = false;
            for (JsonNode a : done.get("next_actions")) if (a.get("tool").asText().equals("start_profile") && a.at("/arguments/host").asText().equals("me@gpu")) onHost = true;
            assertTrue(onHost, done.get("next_actions").toString());
            ObjectNode again = call("rerun", AgentApi.args("session", done.get("session").asText(), "wait_s", 60));
            assertEquals("completed", again.get("status").asText());
            ObjectNode e = error("start_profile", AgentApi.args("host", "me@gpu", "project", "nope", "targets", List.of("ptx:2:0"), "wait_s", 60));
            assertEquals("unknown-project", e.at("/details/remote_error_code").asText(), e.toString());
        } finally {
            Remote.ssh = before;
        }
    }

    @Test
    void anInconclusiveBeforeAfterSuggestsMoreLaunches() {
        ObjectNode first = call("start_profile", program("targets", List.of("ptx:2:0"), "repeat", 1, "wait_s", 30));
        ObjectNode after = call("rerun", AgentApi.args("session", first.get("session").asText(), "wait_s", 30));
        assertTrue(after.at("/diff/test/method").asText().startsWith("threshold"), after.toString());
        JsonNode more = after.at("/next_actions/0");
        assertEquals("rerun", more.get("tool").asText());
        assertEquals(after.get("session").asText(), more.at("/arguments/session").asText());
        assertEquals(first.get("session").asText(), more.at("/arguments/compare_with").asText());
        ObjectNode args = ((ObjectNode) more.get("arguments")).deepCopy();
        args.put("wait_s", 30);
        ObjectNode again = call("rerun", args);
        assertEquals(first.get("session").asText(), again.at("/diff/before").asText());
        assertEquals("given", again.at("/diff/against").asText());
        assertEquals(3, again.at("/diff/test/n/1").asInt());
    }

    @Test
    void workGroupHints() throws Exception {
        Files.writeString(work.resolve("Main.java"), "class Main {\n  void run() {\n    WorkerGrid grid = new WorkerGrid1D(n);\n"
                + "    grid.setLocalWork(16, 1, 1);\n  }\n}\n");
        ObjectNode h = AgentHints.codeHints(Json.parse("{\"id\": \"low-occupancy\"}"), List.of(work));
        assertEquals(1, h.get("edits").size(), h.toString());
        assertEquals(4, h.at("/edits/0/line").asInt());
        assertEquals("grid.setLocalWork(wg, 1, 1);", h.at("/edits/0/suggested").asText());
        Files.writeString(work.resolve("Main.java"), "class Main {\n  void run() {\n    TornadoExecutionPlan plan = new TornadoExecutionPlan(g);\n  }\n}\n");
        h = AgentHints.codeHints(Json.parse("{\"id\": \"device-idle\"}"), List.of(work));
        assertEquals(3, h.at("/edits/0/line").asInt());
        assertTrue(h.at("/edits/0/suggested").asText().contains("withGridScheduler(new GridScheduler"));
    }

    @Test
    void kernelBoundHintPointsAtTheKernel() throws Exception {
        Path src = Files.createDirectories(work.resolve("kb"));
        Files.writeString(src.resolve("MatMul.java"), "package demo;\npublic class MatMul {\n"
                + "    public static void matrixMultiplication(FloatArray a, FloatArray b, FloatArray c, int n) {\n"
                + "        for (@Parallel int i = 0; i < n; i++) { }\n    }\n}\n");
        JsonNode finding = Json.parse("{\"id\": \"kernel-bound\", \"tasks\": [{\"task\": \"s0.t0\", \"method\": \"demo.MatMul.matrixMultiplication\"}]}");
        ObjectNode h = AgentHints.codeHints(finding, List.of(src));
        assertEquals(1, h.get("edits").size(), h.toString());
        assertEquals(3, h.at("/edits/0/line").asInt());
        assertTrue(h.at("/edits/0/suggested").asText().contains("KernelContext"));
        Files.writeString(src.resolve("MatMul.java"), "package demo;\npublic class MatMul {\n"
                + "    public static void matrixMultiplication(KernelContext context, FloatArray a) {\n    }\n}\n");
        h = AgentHints.codeHints(finding, List.of(src)); // already uses KernelContext: the next step
        assertEquals(1, h.get("edits").size(), h.toString());
        assertTrue(h.at("/edits/0/suggested").asText().contains("already tiled"));
        Files.writeString(src.resolve("MatMul.java"), "package demo;\npublic class MatMul {\n"
                + "    public static void matrixMultiplication(KernelContext context, FloatArray a) {\n"
                + "        context.simdgroupMatrixMultiplyAccumulate(acc, ma, mb, acc);\n    }\n}\n");
        String simd = AgentHints.codeHints(finding, List.of(src)).at("/edits/0/suggested").asText();
        assertTrue(simd.contains("with matrix operations") && !simd.contains("simdgroup"), simd);
    }

    @Test
    void adaptiveRepetitions() throws Exception {
        assertTrue(Runner.precise(List.of(1.0, 1.0, 1.0)) && !Runner.precise(List.of(1.0, 1.5)) && !Runner.precise(List.of(1.0)));
        // ~0.9 s per launch: start-up noise of a few ms stays well under 1% of the mean
        ObjectNode steady = call("start_profile", program("args", List.of("--extra-ms", "750"), "repeat", 2, "max_repeat", 6,
                "targets", List.of("ptx:2:0"), "wait_s", 60));
        JsonNode adaptive = api.sessions.get(steady.get("session").asText()).passes().get(0).get("adaptive");
        assertEquals("precise", adaptive.get("stopped").asText(), steady.toString());
        assertTrue(steady.get("repetitions").asInt() < 6);
        ObjectNode noisy = call("start_profile", program("args", List.of("--jitter-ms", "300"), "repeat", 2, "max_repeat", 5,
                "targets", List.of("ptx:2:0"), "wait_s", 60));
        adaptive = api.sessions.get(noisy.get("session").asText()).passes().get(0).get("adaptive");
        assertEquals(5, noisy.get("repetitions").asInt());
        assertEquals("limit", adaptive.get("stopped").asText());
        ObjectNode plan = call("start_profile", program("repeat", 2, "max_repeat", 6, "targets", List.of("ptx:2:0"), "dry_run", true));
        assertEquals(6, plan.get("launches").asInt());
        assertTrue(plan.get("equivalent_command").asText().contains("--repeat 2 --max-repeat 6"), plan.toString());
    }

    @Test
    void parallelAndLayoutHints() throws Exception {
        String src = """
                package demo;

                public class Nbody {
                    public static void step(Particle[] bodies, FloatArray pos, int n, java.util.List<Float> weights) {
                        for (int i = 0; i < n; i++) {
                            for (int j = 0; j < n; j++) {
                                pos.set(i, pos.get(j) + 1f); // { not a brace that counts }
                            }
                        }
                    }

                    public static void other(FloatArray a) {
                        for (int k = 0; k < 4; k++) { a.set(k, 0f); }
                    }
                }
                """;
        Files.writeString(work.resolve("Nbody.java"), src);
        JsonNode tasks = Json.parse("[{\"method\": \"demo.Nbody.step\"}]");
        ObjectNode f = Json.object();
        f.put("id", "java-faster").set("tasks", tasks);
        ObjectNode h = AgentHints.codeHints(f, List.of(work));
        assertEquals(1, h.get("edits").size(), h.toString());
        assertEquals(5, h.at("/edits/0/line").asInt());
        assertEquals("for (@Parallel int i = 0; i < n; i++) {", h.at("/edits/0/suggested").asText());
        f.put("id", "not-accelerated");
        h = AgentHints.codeHints(f, List.of(work));
        assertEquals(2, h.get("edits").size(), h.toString());
        assertTrue(h.at("/edits/0/suggested").asText().contains("bodies") && h.at("/edits/1/suggested").asText().contains("weights"));
        Files.writeString(work.resolve("Nbody.java"), src.replace("for (int i", "for (@Parallel int i"));
        f.put("id", "java-faster");
        assertEquals(0, AgentHints.codeHints(f, List.of(work)).get("edits").size());
    }

    @Test
    void attachToARunningJvm() throws Exception {
        Path sleeper = Files.writeString(tmp.resolve("Sleeper.java"),
                "public class Sleeper { public static void main(String[] a) throws Exception { Thread.sleep(120_000); } }");
        String java = Path.of(System.getProperty("java.home"), "bin", Command.IS_WINDOWS ? "java.exe" : "java").toString();
        Process p = new ProcessBuilder(java, sleeper.toString()).start();
        try {
            assumeTrue(api.env().jdk.jcmd() != null && !api.env().jdk.jcmd().isEmpty(), "attach needs jcmd");
            long pid = p.pid();
            boolean listed = false;
            for (int i = 0; i < 40 && !listed; i++) {
                for (JsonNode j : call("jvms", Json.object()).get("jvms")) if (j.get("pid").asLong() == pid) listed = true;
                if (!listed) AgentApi.sleep(250);
            }
            assertTrue(listed, "the JVM is listed");
            for (JsonNode j : call("jvms", Json.object()).get("jvms")) assertNotEquals(ProcessHandle.current().pid(), j.get("pid").asLong());
            assertEquals("invalid-argument", error("attach", AgentApi.args("pid", (int) ProcessHandle.current().pid())).get("code").asText());
            ObjectNode done = call("attach", AgentApi.args("pid", (int) pid, "goal", "java", "duration_s", 2));
            assertEquals("attach", done.get("kind").asText());
            assertEquals("completed", done.get("status").asText(), done.toString());
            assertTrue(api.sessions.get(done.get("session").asText()).tools().equals(List.of("jfr")));
            api.policy.allowAttach = false;
            assertEquals("policy-denied", error("attach", AgentApi.args("pid", (int) pid)).get("code").asText());
        } finally {
            p.destroyForcibly().waitFor();
        }
    }

    // -- the MCP server --------------------------------------------------------------------------------

    @Test
    void mcpProtocol() throws Exception {
        PipedOutputStream feed = new PipedOutputStream();
        BufferedReader in = new BufferedReader(new InputStreamReader(new PipedInputStream(feed, 1 << 16), StandardCharsets.UTF_8));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        McpServer server = new McpServer(api, out, "test");
        Thread t = new Thread(() -> {
            try {
                server.serve(in);
            } catch (Exception ignored) {
                // stdin closed
            }
        });
        t.start();
        java.util.function.Function<String, JsonNode> request = line -> {
            try {
                feed.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                feed.flush();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            int id = Json.parse(line).path("id").asInt(-1);
            long deadline = System.currentTimeMillis() + 60_000;
            while (System.currentTimeMillis() < deadline) {
                for (String l : bytes.toString(StandardCharsets.UTF_8).split("\n")) {
                    if (l.isBlank()) continue;
                    JsonNode m = Json.parse(l);
                    if (m.path("id").asInt(-2) == id && (m.has("result") || m.has("error"))) return m;
                }
                AgentApi.sleep(50);
            }
            throw new AssertionError("no answer to " + line);
        };
        JsonNode init = request.apply("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\"}}");
        assertEquals("2025-06-18", init.at("/result/protocolVersion").asText());
        assertFalse(init.at("/result/instructions").asText().isEmpty());
        assertEquals(AgentApi.toolDefinitions().size(), request.apply("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}").at("/result/tools").size());
        assertEquals(-32601, request.apply("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"nope\"}").at("/error/code").asInt());
        JsonNode bad = request.apply("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"start_profile\",\"arguments\":{\"targets\":[\"x\"]}}}");
        assertTrue(bad.at("/result/isError").asBoolean());
        assertEquals("app-missing", bad.at("/result/structuredContent/error/code").asText());
        ObjectNode call = Json.object();
        call.put("jsonrpc", "2.0").put("id", 5).put("method", "tools/call");
        ObjectNode params = call.putObject("params");
        params.put("name", "start_profile");
        params.putObject("_meta").put("progressToken", "t");
        params.set("arguments", program("targets", List.of("ptx:2:0"), "repeat", 2));
        JsonNode ok = request.apply(Json.compact(call));
        assertFalse(ok.at("/result/isError").asBoolean(), ok.toString());
        assertEquals("completed", ok.at("/result/structuredContent/status").asText());
        assertTrue(bytes.toString(StandardCharsets.UTF_8).contains("notifications/progress"));
        String sid = ok.at("/result/structuredContent/session").asText();
        JsonNode advice = request.apply("{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"resources/read\",\"params\":{\"uri\":\"tornado-perf://session/" + sid + "/advice\"}}");
        assertEquals(sid, Json.parse(advice.at("/result/contents/0/text").asText()).get("session").asText());
        // a long run, then the client goes away: the run is stopped
        ObjectNode slow = Json.object();
        slow.put("jsonrpc", "2.0").put("id", 7).put("method", "tools/call");
        ObjectNode sp = slow.putObject("params");
        sp.put("name", "start_profile");
        sp.set("arguments", program("targets", List.of("ptx:2:0"), "args", List.of("--size", "400000"), "wait_s", 0));
        JsonNode running = request.apply(Json.compact(slow));
        String slowId = running.at("/result/structuredContent/session").asText();
        assertEquals("running", running.at("/result/structuredContent/status").asText());
        feed.close();
        t.join(30_000);
        assertFalse(t.isAlive());
        assertEquals(Session.CANCELLED, api.sessions.get(slowId).status());
    }
}
