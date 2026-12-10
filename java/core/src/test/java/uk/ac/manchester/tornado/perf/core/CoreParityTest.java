// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Device parsing and the compatibility matrix give the expected answers (src/test/resources/parity). */
class CoreParityTest {
    static final Path DATA = Path.of(System.getProperty("user.dir")).resolve("../testdata").normalize();

    static JsonNode expected(String name) throws Exception {
        try (InputStream in = CoreParityTest.class.getResourceAsStream("/parity/" + name)) {
            return Json.MAPPER.readTree(in);
        }
    }

    static List<Target> parse(String file) throws Exception {
        return Devices.parseDevices(Files.readString(DATA.resolve(file + ".txt")));
    }

    @Test
    void devicesAreParsedTheSameWay() throws Exception {
        JsonNode exp = expected("devices.json");
        for (String file : List.of("devices_mixed", "devices_pocl", "devices_cuda_rog", "devices_hip_rog")) {
            List<Target> targets = parse(file);
            assertEquals(exp.get(file).size(), targets.size(), file);
            for (int i = 0; i < targets.size(); i++) assertEquals(exp.get(file).get(i), targets.get(i).toJson(), file + " #" + i);
        }
    }

    @Test
    void compatibilityMatrixGivesTheSameAnswers() throws Exception {
        try (Golden g = new Golden(Path.of(System.getProperty("user.dir")).resolve("src/test/resources/parity/compat.json"))) {
            JsonNode cases = g.want("");
            for (int i = 0; i < cases.size(); i++) {
                JsonNode c = cases.get(i);
                List<Target> targets = new ArrayList<>(parse(c.get("devices").asText()));
                targets.add(Target.JAVA_BASELINE);
                Target t = targets.stream().filter(x -> x.key().equals(c.get("key").asText())).findFirst().orElseThrow();
                Compat.Support s = Compat.evaluate(c.get("tool").asText(), t, c.get("os").asText(), c.get("host").asText());
                String where = c.get("tool").asText() + " on " + c.get("key").asText() + " / " + c.get("os").asText();
                g.check("/" + i + "/status", s.status(), (want, got) -> assertEquals(want.asText(), got.asText(), where));
                g.check("/" + i + "/reason", s.reason(), (want, got) -> assertEquals(want.asText(), got.asText(), where));
            }
        }
    }

    @Test
    void ansiCodesAreIgnored() {
        List<Target> t = Devices.parseDevices("Driver: Metal\n  Tornado device=0:0  (DEFAULT)\n\t\u001b[32mMETAL\u001b[0m --  [Apple] -- Apple M4 Pro\n");
        assertEquals("metal:0:0", t.get(0).key());
        assertEquals("apple", t.get(0).vendor);
    }

    @Test
    void theHipBackendIsItsOwn() {
        assertEquals("hip", Devices.normalizeBackend("HIPDriver"));
        assertEquals("opencl", Devices.normalizeBackend("Chip OpenCL")); // "chip" is not HIP
    }

    @Test
    void theLauncherGetsTheChosenSdkEvenWithAnotherTornadovmHome() {
        // the 8.x launcher reads TORNADOVM_HOME: the shell's (another install) must not win over the SDK the toolkit found
        java.util.Map<String, String> shell = java.util.Map.of("TORNADOVM_HOME", "/sdk/8.1-cuda", "TORNADO_SDK", "/sdk/8.1-cuda", "PATH", "/usr/bin");
        java.util.Map<String, String> env = Probes.launcherEnv(shell, "/sdk/8.2-hip", "");
        assertEquals("/sdk/8.2-hip", env.get("TORNADOVM_HOME"));
        assertEquals("/sdk/8.2-hip", env.get("TORNADO_SDK"));
        assertEquals("/sdk/8.1-cuda", Probes.launcherEnv(shell, "", "").get("TORNADOVM_HOME")); // no SDK chosen: the shell's stays
    }

    @Test
    void tornadovmHelpersAreNotDoublePrecision(@org.junit.jupiter.api.io.TempDir Path tmp) throws Exception {
        // TornadoVM 8.2's HIP C puts helpers such as tc_isnan(double x) before every kernel (rog: a float-only MatMul on a
        // Radeon 890M was flagged as FP64). Only the program's own code counts.
        String real = Files.readString(DATA.resolve("kernels_hip_rog.txt"));
        JsonNode hip = kernels(tmp, real);
        assertEquals(1, hip.at("/metrics/kernels").asInt());
        assertEquals(0, hip.at("/metrics/fp64_lines").asInt());
        assertEquals(false, hip.get("fp64").asBoolean());
        JsonNode doubled = kernels(tmp, real.replace("  float v15;", "  double v15;")); // a double in the kernel itself still counts
        assertEquals(true, doubled.get("fp64").asBoolean());
        assertEquals("[\"double v15;\"]", doubled.get("fp64_examples").toString());
        JsonNode unguarded = kernels(tmp, "static __device__ __forceinline__ bool tc_isnan(double x) { return x != x; }\n"
                + "extern \"C\" __global__ void k(float *a) {\n  a[0] = 1.0f;\n}\n"); // a helper outside the guard is still TornadoVM's
        assertEquals(false, unguarded.get("fp64").asBoolean());
    }

    static JsonNode kernels(Path dir, String text) throws Exception {
        Files.writeString(dir.resolve("stdout.log"), text);
        return Adapters.kernelsSummary(dir, List.of(Adapters.artifact("tornado-kernels", "kernels", "stdout.log", "Generated kernel code")));
    }
}
