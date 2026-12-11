// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Whole runs on the rog's HIP device (its `tornado --devices` output) with the stand-in TornadoVM and rocprofv3
 * (java/testdata/fake_rocprofv3.py): the rocprofv3 pass, its kernel statistics matched to TornadoVM's task, the
 * hardware check's kernel times, and a profiler that crashes. Linux only, as rocprofv3.
 */
@EnabledOnOs(OS.LINUX)
class HipScenarioTest {
    static final Path DATA = RunnerTest.DATA;

    @TempDir
    Path tmp;
    Environment env;
    SessionStore store;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Command.which("python3").isPresent(), "the stand-ins need Python");
        Path bin = Files.createDirectories(tmp.resolve("sdk/bin"));
        Files.copy(DATA.resolve("devices_hip_rog.txt"), bin.resolve("devices_mixed.txt"));  // the stand-in prints this file
        Files.copy(DATA.resolve("bytecodes.txt"), bin.resolve("bytecodes.txt"));
        Files.copy(DATA.resolve("fake_tornado.py"), bin.resolve("tornado.py"));
        Settings s = new Settings();
        s.tornadoSdk = tmp.resolve("sdk").toString();
        env = Environment.discover(s);
        store = new SessionStore(tmp.resolve("sessions"));
        rocprof(3_000_000);
    }

    /** rocprofv3's stand-in, reporting this total kernel time over five calls. */
    void rocprof(long totalNs) throws Exception {
        Path fake = tmp.resolve("rocprofv3.py");
        Files.writeString(fake, Files.readString(DATA.resolve("fake_rocprofv3.py")).replace("KERNEL_TOTAL_NS = 3000000", "KERNEL_TOTAL_NS = " + totalNs));
        assertTrue(fake.toFile().setExecutable(true));
        Tools.Status st = env.tools.get("rocprofv3");
        assumeTrue(st != null, "no rocprofv3 tool entry");
        st.installed = true;
        st.path = fake.toString();
        env.tools.values().forEach(t -> { if (!t.id.equals("rocprofv3") && !Tools.BUILTIN.containsKey(t.id)) t.installed = false; });
    }

    RunConfig app(String... args) {
        RunConfig c = new RunConfig();
        c.name = "matmul";
        c.classpath = tmp.toString();
        c.mainClass = "demo.Main";
        c.appArgs = new ArrayList<>(List.of(args));
        c.deviceTasks = List.of("compute.mxm");
        return c;
    }

    @Test
    void theHipDeviceIsFoundAndRocprofv3IsSupportedOnIt() {
        Target hip = env.target("hip:0:0");
        assertEquals("amd", hip.vendor);
        assertEquals("gpu", hip.deviceType);
        Compat.Support s = Compat.evaluate("rocprofv3", hip, "linux", "amd");
        assertEquals("supported", s.status());
        assertTrue(s.verified());  // checked on the rog
    }

    @Test
    void aRocprofv3PassGivesKernelStatisticsMatchedToTheTask() throws Exception {
        Session s = new Runner(store).start(env, app(), env.target("hip:0:0"), List.of("tornado-profiler", "rocprofv3"), true);
        assertEquals(Session.COMPLETED, s.status(), s.message());
        String command = s.passes().get(1).get("command").toString();
        assertTrue(command.contains("\"--kernel-trace\",\"--stats\",\"--output-format\",\"csv\""), command);
        JsonNode kernels = s.summaries().at("/rocprofv3/kernels");
        assertEquals("MatMul_matrixMultiplication", kernels.get(0).get("name").asText(), kernels.toString());
        assertEquals(5, kernels.get(0).get("calls").asInt());
        assertEquals(3_000_000.0, kernels.get(0).get("time_ns").asDouble());
        JsonNode row = Correlation.correlate(s).at("/rows/0");
        assertEquals("compute.mxm", row.get("task").asText());
        assertEquals(3_000_000.0, row.get("device_kernel_ns").asDouble(), row.toString());  // lookUpBufferAddress is not the task
    }

    @Test
    void theHardwareCheckComparesRocprofv3WithTornadoVM() throws Exception {
        HwCheck.Options o = new HwCheck.Options(List.of("devices", "kernel-times"), List.of("hip"), app(), false);
        JsonNode r = HwCheck.run(env, store, o, x -> { });
        assertTrue(r.get("passed").asBoolean(), r.toString());  // 600 us per call from both
        assertEquals("rocprofv3", r.at("/checks/1/data/runs/0/tool").asText());
        assertEquals(0.0, r.at("/checks/1/data/runs/0/tasks/0/difference").asDouble());
        rocprof(3_600_000);  // 720 us per call: 20% more than TornadoVM's
        r = HwCheck.run(env, store, o, x -> { });
        assertEquals("fail", r.at("/checks/1/status").asText(), r.toString());
        assertTrue(r.at("/checks/1/detail").asText().contains("rocprofv3 on hip:0:0: compute.mxm 20.0% off"), r.at("/checks/1/detail").asText());
    }

    @Test
    void aProfilerThatCrashesFailsTheRunAndSaysWhy() throws Exception {
        Session s = new Runner(store).start(env, app("ROCPROF_FAIL"), env.target("hip:0:0"), List.of("tornado-profiler", "rocprofv3"), true);
        assertEquals(Session.FAILED, s.status());
        assertTrue(s.message().contains("Pass 2 exited with code 134"), s.message());
        assertTrue(s.message().contains("HSA_STATUS_ERROR_OUT_OF_RESOURCES"), s.message());
        JsonNode d = Comparison.diff(new Runner(store).start(env, app(), env.target("hip:0:0"), List.of("tornado-profiler", "rocprofv3"), true), s);
        assertTrue(d.has("unfinished"), d.toString());  // a diff against the crashed run says so instead of comparing numbers
    }
}
