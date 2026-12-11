// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The hardware check against the stand-in TornadoVM and Nsight Systems (java/testdata). */
class HwCheckTest {
    static final Path DATA = RunnerTest.DATA;

    @TempDir
    Path tmp;
    Environment env;
    SessionStore store;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Command.which("python3").isPresent() || Command.which("python").isPresent(), "the fake launcher needs Python");
        Path bin = Files.createDirectories(tmp.resolve("sdk/bin"));
        for (String f : List.of("devices_mixed.txt", "bytecodes.txt")) Files.copy(DATA.resolve(f), bin.resolve(f));
        Files.copy(DATA.resolve("fake_tornado.py"), bin.resolve("tornado.py"));
        Settings s = new Settings();
        s.tornadoSdk = tmp.resolve("sdk").toString();
        env = Environment.discover(s);
        store = new SessionStore(tmp.resolve("sessions"));
    }

    RunConfig app(String... args) {
        RunConfig c = new RunConfig();
        c.name = "demo";
        c.classpath = tmp.toString();
        c.mainClass = "demo.Main";
        c.appArgs = new ArrayList<>(List.of(args));
        c.deviceTasks = List.of("compute.mxm");
        return c;
    }

    ObjectNode run(List<String> checks, List<String> expect, RunConfig app) throws Exception {
        return HwCheck.run(env, store, new HwCheck.Options(checks, expect, app, false), s -> { });
    }

    static JsonNode check(JsonNode report, String id) {
        for (JsonNode c : report.get("checks")) if (c.get("id").asText().equals(id)) return c;
        throw new AssertionError("no check " + id + " in " + report);
    }

    /** Nsight Systems' stand-in, with the kernel's total time over its five calls. */
    void fakeNsys(long totalNs) throws Exception {
        Path nsys = tmp.resolve("nsys.py");
        String text = Files.readString(DATA.resolve("fake_nsys.py"))
                .replace("90.0,2400000,5,480000,", "90.0," + totalNs + ",5," + totalNs / 5 + ",");
        Files.writeString(nsys, text);
        assertTrue(nsys.toFile().setExecutable(true));
        Tools.Status st = env.tools.get("nsight-systems");
        assumeTrue(st != null, "no nsight-systems tool entry");
        st.installed = true;
        st.path = nsys.toString();
        env.tools.values().forEach(t -> { if (!t.id.equals("nsight-systems") && !Tools.BUILTIN.containsKey(t.id)) t.installed = false; });
    }

    @Test
    void devicesPassAndAMissingBackendFails() throws Exception {
        ObjectNode r = run(List.of("devices"), List.of("spirv", "ptx"), app());
        assertEquals("pass", check(r, "devices").get("status").asText(), r.toString());
        assertTrue(r.get("passed").asBoolean());
        assertEquals(1, r.get("hwcheck").asInt());
        r = run(List.of("devices"), List.of("hip", "metal"), app());
        assertEquals("fail", check(r, "devices").get("status").asText());
        assertEquals("Expected backends not found: hip, metal.", check(r, "devices").get("detail").asText());
        assertFalse(r.get("passed").asBoolean());
        assertEquals(1, r.at("/counts/fail").asInt());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void kernelTimesAgreeWithinFivePercentOrTheCheckFails() throws Exception {
        // the stand-in TornadoVM gives 240 us per call on ptx:2:0 (five calls)
        fakeNsys(1_210_000);  // 242 us per call: within 5%
        ObjectNode r = run(List.of("kernel-times"), null, app());
        JsonNode c = check(r, "kernel-times");
        assertEquals("pass", c.get("status").asText(), c.toString());
        JsonNode task = c.at("/data/runs/0/tasks/0");
        assertEquals("ptx:2:0", c.at("/data/runs/0/target").asText());
        assertEquals(240_000.0, task.get("tornado_ns_per_call").asDouble());
        assertEquals(242_000.0, task.get("vendor_ns_per_call").asDouble());
        assertEquals(0.0083, task.get("difference").asDouble());
        double export = c.at("/data/runs/0/export_s").asDouble(-1);
        assertTrue(export >= 0 && export < HwCheck.EXPORT_LIMIT_S, c.toString());  // the stand-in exports at once

        fakeNsys(2_400_000);  // 480 us per call: twice TornadoVM's
        r = run(List.of("kernel-times"), null, app());
        c = check(r, "kernel-times");
        assertEquals("fail", c.get("status").asText(), c.toString());
        assertTrue(c.get("detail").asText().contains("nsight-systems on ptx:2:0: compute.mxm 100.0% off (480000 vs 240000 ns per call)"),
                c.get("detail").asText());
        assertTrue(HwCheck.toMarkdown(r).contains("| nsight-systems | ptx:2:0 | compute.mxm | 240000 | 480000 | 100.0% |"));
    }

    @Test
    void kernelTimesAreSkippedWithoutAVendorTool() throws Exception {
        env.tools.values().forEach(t -> { if (!Tools.BUILTIN.containsKey(t.id)) t.installed = false; });
        JsonNode c = check(run(List.of("kernel-times"), null, app()), "kernel-times");
        assertEquals("skip", c.get("status").asText());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void theGpuStateIsSampledAndTheSameInTwoRuns() throws Exception {
        JsonNode c = check(run(List.of("gpu-state"), null, app()), "gpu-state");
        assertEquals("skip", c.get("status").asText(), c.toString());  // the build's nvidia-smi is "none": no GPU state
        System.setProperty("tornado.perf.nvidiaSmi", DATA.resolve("fake_nvidia_smi.py").toString());
        try {
            c = check(run(List.of("gpu-state"), null, app("--extra-ms", "1200")), "gpu-state");  // long enough to be held back in both
            assertEquals("pass", c.get("status").asText(), c.toString());
            assertEquals(2, c.at("/data/runs").size());
            for (JsonNode r : c.at("/data/runs")) assertTrue(r.get("samples").asInt() > 0, r.toString());
            assertTrue(c.get("detail").asText().startsWith("ptx:2:0: thermal slowdown"), c.get("detail").asText());
        } finally {
            System.setProperty("tornado.perf.nvidiaSmi", "none");
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void twoDevicesAtOnceRecordEachOther() throws Exception {
        JsonNode c = check(run(List.of("concurrent"), null, app()), "concurrent");
        assertEquals("skip", c.get("status").asText());  // the machine-wide lock allows one measurement at a time
        assertTrue(c.get("detail").asText().contains("TORNADO_PERF_LOCK_SCOPE=device"));
        System.setProperty("tornado.perf.lockScope", "device");
        try {
            ObjectNode r = run(List.of("concurrent"), null, app("--extra-ms", "800"));
            c = check(r, "concurrent");
            assertEquals("pass", c.get("status").asText(), c.toString());
            assertEquals(2, c.get("sessions").size());
            for (JsonNode run : c.at("/data/runs")) assertTrue(run.get("records_other").asBoolean(), run.toString());
        } finally {
            System.clearProperty("tornado.perf.lockScope");
        }
    }

    @Test
    void manualChecksSayWhatToDoAndTheReportIsWritten() throws Exception {
        ObjectNode r = run(List.of("install", "metal"), null, app());
        assertEquals("manual", check(r, "install").get("status").asText());
        assertEquals("skip", check(r, "metal").get("status").asText());  // no Metal device here
        assertTrue(r.get("passed").asBoolean());  // manual and skipped checks do not fail the run
        Path[] files = HwCheck.writeReport(r, tmp.resolve("out"));
        assertEquals(r, Json.parse(Files.readString(files[0])));
        assertTrue(Files.readString(files[1]).contains("| Install and upgrade | manual |"));
        assertThrows(IllegalArgumentException.class, () -> run(List.of("nope"), null, app()));
    }

    @Test
    void theMatrixCheckComparesObservedWithExpected() throws Exception {
        env.tools.values().forEach(t -> { if (!t.id.equals("tornado-profiler")) t.installed = false; });
        JsonNode c = check(run(List.of("matrix"), null, app()), "matrix");
        assertEquals("pass", c.get("status").asText(), c.toString());
        assertEquals("5 agree, 0 disagree, 1 not compared.", c.get("detail").asText());  // the plain-Java baseline is skipped
    }
}
