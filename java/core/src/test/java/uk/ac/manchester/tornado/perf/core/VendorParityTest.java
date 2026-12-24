// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Vendor profilers, async-profiler and JMH results on recorded outputs, against the expected results. */
class VendorParityTest {
    static final Path FIXTURES = Path.of(System.getProperty("user.dir")).resolve("src/test/resources/parity/vendor");

    @TempDir
    Path tmp;

    static JsonNode norm(JsonNode n) throws Exception {
        return Json.MAPPER.readTree(Json.MAPPER.writeValueAsString(n));
    }

    static List<JsonNode> artifacts(JsonNode expected, String tool) {
        Map<String, String[][]> arts = Map.of(
                "nsight-systems", new String[][]{{"report", "nsys.nsys-rep", "Nsight Systems report"},
                    {"export", "nsys-stats_cuda_gpu_kern_sum.csv", "cuda_gpu_kern_sum"}, {"export", "nsys-stats_cuda_gpu_mem_time_sum.csv", "cuda_gpu_mem_time_sum"}},
                "vtune", new String[][]{{"export", "vtune-hotspots.csv", "hotspots"}, {"export", "vtune-gpu.csv", "gpu"}},
                "uprof", new String[][]{{"export", "uprof/run1/report.csv", "report"}},
                "perf", new String[][]{{"export", "perf-report.txt", "perf report"}},
                "rocprofv3", new String[][]{{"export", "rocprof/host/run_kernel_stats.csv", "kernel_stats"}},
                "async-profiler", new String[][]{{"flamegraph", "async-profiler.collapsed", "Collapsed stacks"}},
                "jmh", new String[][]{{"report", "jmh.json", "JMH results"}},
                "rgp", new String[][]{{"report", "capture1.rgp", "RGP capture"}, {"report", "capture2.rgp", "RGP capture"}});
        List<JsonNode> out = new ArrayList<>();
        for (String[] a : arts.get(tool)) out.add(Adapters.artifact(tool, a[0], a[1], a[2]));
        return out;
    }

    @Test
    void nsightSystemsForWindowsHasNoOsrt() {
        for (String[] c : new String[][]{{"java", "windows", "none"}, {"opencl", "windows", "none"}, {"cuda", "windows", "cuda,nvtx"}, {"java", "linux", "osrt"}}) {
            Adapters.Context ctx = new Adapters.Context(Path.of("/S"), Path.of("/S/pass-1"), new Target(c[0], "nvidia", "gpu", "RTX"), c[1],
                    Map.of(), "", "", Json.object());
            List<String> command = VendorAdapters.NSIGHT_SYSTEMS.wrap(ctx, List.of("java", "Main"));
            assertEquals(c[2], command.get(command.indexOf("-t") + 1), String.join(" ", c));
        }
    }

    /** TornadoVM's and Maven's bin folders also hold the scripts of other systems, which Windows cannot run. */
    @Test
    void windowsRunsOnlyFilesWithAnExtension() {
        Path bin = Path.of("bin");
        assertEquals(List.of(bin.resolve("tornado.exe"), bin.resolve("tornado.cmd"), bin.resolve("tornado.bat")), Command.candidates(bin, "tornado", true));
        assertEquals(List.of(bin.resolve("tornado.py")), Command.candidates(bin, "tornado.py", true));
        assertEquals(List.of(bin.resolve("tornado")), Command.candidates(bin, "tornado", false));
    }

    @Test
    void perfNamesWithoutTheIpcColumnsOfNewerVersions() throws Exception {
        String pad = " ".repeat(120);
        Files.writeString(tmp.resolve("perf-report.txt"), "# Overhead  Symbol  IPC   [IPC Coverage]\n"
                + "     2.26%  [.] Interpreter" + pad + "-      -            \n"
                + "     0.47%  [.] void MatMul.main(java.lang.String[])" + pad + "1.25  [ 40.0%]    \n"
                + "     0.30%  [k] operator- (a - b)\n");
        JsonNode hot = VendorAdapters.perfSummary(tmp, List.of(Adapters.artifact("perf", "export", "perf-report.txt", "perf report"))).get("hot_methods");
        assertEquals(List.of("Interpreter", "void MatMul.main(java.lang.String[])", "operator- (a - b)"), List.of(hot.get(0).get("method").asText(),
                hot.get(1).get("method").asText(), hot.get(2).get("method").asText()));
    }

    @Test
    void summariesAsInPython() throws Exception {
        Adapters.init();
        JsonNode expected = Json.read(FIXTURES.resolve("expected.json"));
        Path files = FIXTURES.resolve("files");
        int n = 0;
        for (var it = expected.get("summaries").fields(); it.hasNext(); n++) {
            var e = it.next();
            var f = SessionStore.SUMMARIZERS.get(e.getKey());
            assertEquals(norm(e.getValue()), norm(f.apply(files, artifacts(expected, e.getKey()))), e.getKey());
            assertEquals(norm(expected.get("empty").get(e.getKey())), norm(f.apply(files, List.of())), e.getKey() + " without output");
        }
        assertEquals(8, n);
    }

    @Test
    void commandsAndOptionsAsInPython() throws Exception {
        JsonNode expected = Json.read(FIXTURES.resolve("expected.json"));
        Map<String, Target> targets = Map.of("ptx", new Target("ptx", "nvidia", "gpu", "RTX"),
                "intel-gpu", new Target("spirv", "intel", "gpu", "Arc"), "cpu", new Target("opencl", "intel", "cpu", "Core"));
        Map<String, Tools.Status> tools = new LinkedHashMap<>();
        Tools.Status nsys = new Tools.Status("nsight-systems", "Nsight", true);
        nsys.path = "/opt/nsys/bin/nsys";
        Tools.Status ap = new Tools.Status("async-profiler", "async-profiler", true);
        ap.path = "/opt/ap/bin/asprof";
        ap.notes.add("agent: /opt/ap/lib/libasyncProfiler.so");
        tools.put(nsys.id, nsys);
        tools.put(ap.id, ap);
        List<String> command = List.of("java", "-cp", "app.jar", "demo.Main", "512");
        int n = 0;
        for (var it = expected.get("wrap").fields(); it.hasNext(); n++) {
            var e = it.next();
            String key = e.getKey();
            ObjectNode options = key.endsWith("+options") ? (ObjectNode) Json.parse("{\"vtune\": {\"analysis\": \"memory-access\"}, "
                    + "\"nsight-systems\": {\"trace\": \"cuda\"}, \"uprof\": {\"config\": \"assess\"}, \"async-profiler\": {\"event\": \"alloc\"}}") : Json.object();
            Adapters.Context ctx = new Adapters.Context(Path.of("/S"), Path.of("/S/pass-1"), targets.get(key.replace("+options", "")), "linux",
                    tools, "", "", options);
            for (var t = e.getValue().fields(); t.hasNext(); ) {
                var w = t.next();
                List<String> actual = Adapters.ALL.get(w.getKey()).wrap(ctx, command).stream().map(s -> s.replace('\\', '/')).toList();
                assertEquals(Json.strings(w.getValue()), actual, key + " " + w.getKey());
            }
            for (var t = expected.get("jvm_options").get(key).fields(); t.hasNext(); ) {
                var o = t.next();
                List<String> actual = Adapters.ALL.get(o.getKey()).jvmOptions(ctx).stream().map(s -> s.replace('\\', '/')).toList();
                assertEquals(Json.strings(o.getValue()), actual, key + " " + o.getKey());
            }
        }
        assertEquals(6, n);
        for (var it = expected.get("manual").fields(); it.hasNext(); ) {
            var e = it.next();
            assertTrue(Adapters.ALL.get(e.getKey()).manualCapture());
            assertEquals(Json.strings(e.getValue()), Adapters.ALL.get(e.getKey()).instructions(null));
        }
    }

    @Test
    void csvAsPythonReadsIt() {
        List<Map<String, String>> rows = VendorAdapters.readCsvRows("banner\n# a,b,c\nA,B,C\n\"x, y\",\"say \"\"hi\"\"\",3,extra\n\n1\n");
        assertEquals(2, rows.size());
        assertEquals("x, y", rows.get(0).get("A"));
        assertEquals("say \"hi\"", rows.get(0).get("B"));
        assertEquals(null, rows.get(1).get("B"));
        assertEquals(1234.5, VendorAdapters.toFloat(" 1,234.5% ", 0));
        assertTrue(Double.isNaN(VendorAdapters.toFloat("nan", 0)));
        assertEquals(-1, VendorAdapters.toFloat("12 ms", -1));
        assertEquals(-1, VendorAdapters.toFloat("1d", -1));
    }

    /** A run wrapped by a stand-in for Linux perf: the command it runs, its data, report and summary. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aRunWrappedByPerf() throws Exception {
        assumeTrue(Command.which("python3").isPresent(), "the fake launcher needs Python");
        Path data = Path.of(System.getProperty("user.dir")).resolve("../testdata").normalize();
        Path bin = Files.createDirectories(tmp.resolve("sdk/bin"));
        for (String f : List.of("devices_mixed.txt", "bytecodes.txt")) Files.copy(data.resolve(f), bin.resolve(f));
        Files.copy(data.resolve("fake_tornado.py"), bin.resolve("tornado.py"));
        Path perf = tmp.resolve("tools/perf");
        Files.createDirectories(perf.getParent());
        Files.writeString(perf, """
                #!/bin/sh
                case "$1" in
                  --version) echo "perf version 6.8"; exit 0;;
                  record) shift 2; out="$2"; shift 3; echo data > "$out"; exec "$@";;
                  report) cat "%s";;
                esac
                """.formatted(FIXTURES.resolve("files/perf-report.txt")));
        perf.toFile().setExecutable(true);
        Settings s = new Settings();
        s.tornadoSdk = tmp.resolve("sdk").toString();
        s.toolPaths.put("perf", perf.toString());
        Environment env = Environment.discover(s);
        assumeTrue(env.tools.get("perf").installed, "perf stand-in detected");
        Runner runner = new Runner(new SessionStore(tmp.resolve("sessions")));
        RunConfig c = new RunConfig();
        c.name = "demo";
        c.classpath = tmp.toString();
        c.mainClass = "demo.Main";
        c.appArgs = new ArrayList<>(List.of("256"));
        Session session = runner.start(env, c, env.target("spirv:0:0"), List.of("tornado-profiler", "perf"), true);
        assertEquals(Session.COMPLETED, session.status(), session.message());
        assertEquals(2, session.passes().size());  // the vendor tool wraps its own launch
        List<String> second = Json.strings(session.passes().get(1).get("command"));
        assertEquals(List.of(perf.toString(), "record", "-g", "-o"), second.subList(0, 4));
        assertTrue(second.stream().anyMatch(a -> a.contains("-XX:+DumpPerfMapAtExit")), second.toString());
        JsonNode hot = session.summaries().get("perf").get("hot_methods");
        assertEquals("Interpreter", hot.get(0).get("method").asText());
        assertEquals(3, hot.size());
    }

    /** Attach with async-profiler: asprof is started for the JVM's pid and its collapsed stacks summarized. */
    @Test
    @org.junit.jupiter.api.condition.DisabledOnOs(OS.WINDOWS)
    void attachWithAsyncProfiler() throws Exception {
        Path asprof = tmp.resolve("ap/bin/asprof");
        Files.createDirectories(asprof.getParent());
        Files.writeString(asprof, """
                #!/bin/sh
                # asprof -d SECONDS -e cpu -o collapsed -f FILE PID
                echo "Profiling for $2 seconds"
                printf 'Main.main;Main.compute 9\nMain.main;Main.io 1\n' > "$8"
                echo "Done: pid $9"
                """);
        asprof.toFile().setExecutable(true);
        Environment env = Environment.discover(new Settings());
        Tools.Status st = new Tools.Status("async-profiler", "async-profiler", true);
        st.path = asprof.toString();
        Map<String, Tools.Status> tools = new LinkedHashMap<>(env.tools);
        tools.put(st.id, st);
        Environment withAsprof = new Environment(env.hardware, env.tornado, env.jdk, tools);
        Runner runner = new Runner(new SessionStore(tmp.resolve("sessions")));
        long pid = ProcessHandle.current().pid();
        Session s = Attach.start(runner, withAsprof, pid, "demo.Main --fast", List.of("async-profiler"), 1, "", true);
        assertEquals(Session.COMPLETED, s.status(), s.message());
        JsonNode hot = s.summaries().get("async-profiler").get("hot_methods");
        assertEquals("Main.compute", hot.get(0).get("method").asText());
        assertEquals(0.9, hot.get(0).get("share").asDouble(), 1e-9);
        String log = Files.readString(runner.store.path(s.id()).resolve("pass-1/stdout.log"));
        assertTrue(log.contains("Done: pid " + pid), log);

        Tools.Status missing = new Tools.Status("async-profiler", "async-profiler", false);
        tools.put(missing.id, missing);
        Exception e = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> Attach.start(runner,
                new Environment(env.hardware, env.tornado, env.jdk, tools), pid, "x", List.of("async-profiler"), 1, "", true));
        assertEquals("async-profiler is not available.", e.getMessage());
    }
}
