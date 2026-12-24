// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Runs against the stand-in TornadoVM launcher (java/testdata/fake_tornado.py). */
class RunnerTest {
    static final Path DATA = Path.of(System.getProperty("user.dir")).resolve("../testdata").normalize();

    @TempDir
    Path tmp;
    Environment env;
    Runner runner;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Command.which("python3").isPresent() || Command.which("python").isPresent(), "the fake launcher needs Python");
        Path bin = Files.createDirectories(tmp.resolve("sdk/bin"));
        for (String f : List.of("devices_mixed.txt", "bytecodes.txt")) Files.copy(DATA.resolve(f), bin.resolve(f));
        Files.copy(DATA.resolve("fake_tornado.py"), bin.resolve("tornado.py"));
        Settings s = new Settings();
        s.tornadoSdk = tmp.resolve("sdk").toString();
        env = Environment.discover(s);
        runner = new Runner(new SessionStore(tmp.resolve("sessions")));
    }

    /** The same machine, seen as Linux: where the support matrix expects every vendor tool, whatever OS runs the test. */
    static Environment asLinux(Environment e) {
        Probes.Hardware h = e.hardware;
        return new Environment(new Probes.Hardware("linux", h.osRelease(), h.arch(), h.cpuModel(), h.cpuVendor(), h.coresLogical(),
                h.coresPhysical(), h.gpus()), e.tornado, e.jdk, e.tools);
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

    @Test
    void aRunWithRepetitionsCollectsTornadoVMData() throws Exception {
        RunConfig c = app("1024");
        c.repetitions = 2;
        c.warmupRuns = 1;
        Session s = runner.start(env, c, env.target("spirv:0:0"), List.of("tornado-profiler", "tornado-bytecodes", "tornado-kernels"), true);
        assertEquals(Session.COMPLETED, s.status(), s.message());
        JsonNode pass = s.passes().get(0);
        assertEquals(2, pass.get("wall_times").size());
        assertEquals(1, pass.get("warmup_runs").asInt());
        assertTrue(Json.strings(pass.get("command")).contains("--params=1024"));
        assertTrue(pass.get("command").toString().contains("-Dtornado.print.bytecodes.style=legacy"), pass.get("command").toString());
        List<String> kinds = new ArrayList<>();
        s.artifacts().forEach(a -> kinds.add(a.get("kind").asText()));
        assertTrue(kinds.containsAll(List.of("profile", "bytecodes", "kernels", "log")), kinds.toString());
        assertTrue(Files.exists(runner.store.path(s.id()).resolve("pass-1/profile.launch-1.json")));  // earlier launches set aside
        assertEquals(false, s.summaries().get("tornado-kernels").get("fp64").asBoolean());
    }

    @Test
    void aBytecodeLogInTheTableLayoutSaysHowToGetTheOther(@TempDir Path dir) throws Exception {
        Path log = Files.writeString(dir.resolve("table.log"), "\u001b[2m\u256d\u2500 \u001b[0m\u001b[1mTornadoVM bytecodes\u001b[0m\u001b[2m \u00b7 plan 1 \u00b7 \u001b[0ms0\n");
        String message = assertThrows(IllegalArgumentException.class, () -> runner.store.importFile(log, "", "")).getMessage();
        assertTrue(message.contains("--printBytecodes=legacy"), message);
    }

    @Test
    void aComparisonRunsEveryDevice() throws Exception {
        Session parent = runner.startComparison(env, app("512"), List.of(env.target("opencl:1:0"), env.target("opencl:1:1")),
                List.of("tornado-profiler"), true);
        assertEquals(Session.COMPLETED, parent.status(), parent.message());
        assertEquals(2, parent.children().size());
        for (String c : parent.children()) assertEquals(parent.id(), runner.store.get(c).parent());
    }

    @Test
    void aFailureSaysWhy() throws Exception {
        Session s = runner.start(env, app("--fail"), env.target("spirv:0:0"), List.of("tornado-profiler"), true);
        assertEquals(Session.FAILED, s.status());
        assertTrue(s.message().startsWith("Pass 1 exited with code 3.") && s.message().contains("simulated failure"), s.message());
    }

    @Test
    void unknownAndMissingToolsAreRefused() {
        Exception e = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> runner.start(env, app(), env.target("spirv:0:0"), List.of("no-such-tool"), true));
        assertTrue(e.getMessage().contains("is not a tool the toolkit can run"), e.getMessage());
        org.junit.jupiter.api.Assumptions.assumeFalse(env.tools.get("nsight-systems").installed);
        e = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> runner.start(env, app(), env.target("spirv:0:0"), List.of("nsight-systems"), true));
        assertTrue(e.getMessage().contains("NVIDIA Nsight Systems is not installed."), e.getMessage());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void cancelStopsTheProgram() throws Exception {
        RunConfig c = new RunConfig();
        c.name = "sleepy";
        c.mode = "command";
        c.command = "sleep 60";
        Session s = runner.start(env, c, Target.JAVA_BASELINE, List.of(), false);
        long until = System.currentTimeMillis() + 10_000;
        while (runner.handles.get(s.id()).process == null && System.currentTimeMillis() < until) Thread.sleep(50);
        long t0 = System.currentTimeMillis();
        runner.cancel(s.id());
        while (runner.handles.containsKey(s.id()) && System.currentTimeMillis() < until + 20_000) Thread.sleep(50);
        assertTrue(System.currentTimeMillis() - t0 < 15_000);
        assertEquals(Session.CANCELLED, runner.store.get(s.id()).status());
    }

    @Test
    void reRunAndSessionsFromElsewhere() throws Exception {
        Session first = runner.start(env, app("256"), env.target("spirv:0:0"), List.of("tornado-profiler"), true);
        Session again = runner.rerun(env, first.id(), null, false);
        Runner.join(runner.handles.get(again.id()) == null ? dummy() : runner.handles.get(again.id()));
        assertEquals(Session.COMPLETED, runner.store.get(again.id()).status());
        Session foreign = runner.store.get(first.id()).origin("zip:shared.zip");
        foreign.config().putObject("env").put("LD_PRELOAD", "/tmp/x.so");
        runner.store.save(foreign);
        Runner.UntrustedRerun e = org.junit.jupiter.api.Assertions.assertThrows(Runner.UntrustedRerun.class,
                () -> runner.rerun(env, first.id(), null, false));
        assertTrue(e.preview.get("text").asText().contains("LD_PRELOAD"));
    }

    static Runner.Handle dummy() {
        Runner.Handle h = new Runner.Handle("done");
        h.thread = new Thread(() -> { });
        h.thread.start();
        return h;
    }

    @Test
    void hintNamesTheTwoJavas() {
        String hint = Runner.classVersionHint("UnsupportedClassVersionError: MatMul has been compiled by a more recent version of the Java "
                + "Runtime (class file version 71.0), this version of the Java Runtime only recognizes class file versions up to 69.0");
        assertTrue(hint.contains("Java 27") && hint.contains("Java 25") && hint.contains("--release 25"));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aLauncherThatListsNoDevicesSaysWhatItPrinted() throws Exception {
        Path bin = Files.createDirectories(tmp.resolve("other-sdk/bin"));
        Path launcher = Files.writeString(bin.resolve("tornado.py"), "print('Error: this TornadoVM build needs JDK 22 or later')\n");
        assertTrue(launcher.toFile().setExecutable(true));
        Probes.TornadoInstall t = Probes.detectTornado(tmp.resolve("other-sdk").toString());
        assertTrue(t.found && t.targets.isEmpty() && t.version.isEmpty());
        assertEquals(List.of("`tornado --devices` listed no devices. It printed: Error: this TornadoVM build needs JDK 22 or later",
                "`tornado --version` printed no version. It printed: Error: this TornadoVM build needs JDK 22 or later"), t.errors);
    }

    @Test
    void aLauncherThatRejectsTheProgramArgumentsSaysWhy(@TempDir Path dir) throws Exception {
        Path log = dir.resolve("out.log");
        Files.writeString(log, "usage: tornado.py [-h] ...\ntornado.py: error: unrecognized arguments: --transfers=once\n");
        assertTrue(Runner.outputHint(log).contains("pass them with --params"));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void theLauncherGetsTheJdkTheToolkitReports() throws Exception {
        Path jdk = Files.createDirectories(tmp.resolve("jdk-25/bin")).getParent();
        Path java = Files.writeString(jdk.resolve("bin/java"), "#!/bin/sh\necho 'openjdk version \"25\"'\n");
        assertTrue(java.toFile().setExecutable(true));
        Path bin = Files.createDirectories(tmp.resolve("sdk-jdk/bin"));
        Path launcher = Files.writeString(bin.resolve("tornado.py"), // like TornadoVM's launcher: says which Java it found
                "import os, shutil\nprint('JAVA_HOME=' + os.environ.get('JAVA_HOME', '') + ' java=' + str(shutil.which('java')))\n");
        assertTrue(launcher.toFile().setExecutable(true));
        Probes.TornadoInstall t = Probes.detectTornado(tmp.resolve("sdk-jdk").toString(), jdk.toString());
        assertTrue(t.errors.get(0).contains("JAVA_HOME=" + jdk + " java=" + jdk.resolve("bin/java")), t.errors.get(0));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aJdkHomeWithAContentsHomeItDoesNotHaveIsTheJdk() throws Exception {
        Path jdk = Files.createDirectories(tmp.resolve("25.0.2-tem/bin")).getParent();
        Files.writeString(jdk.resolve("bin/java"), "#!/bin/sh\n");
        Path bundle = Files.createDirectories(tmp.resolve("jdk-27.jdk/Contents/Home/bin")).getParent();
        Files.writeString(bundle.resolve("bin/java"), "#!/bin/sh\n");
        assertEquals(jdk.toString(), Probes.jdkHome(jdk.resolve("Contents/Home").toString()));
        assertEquals(jdk.toString(), Probes.jdkHome(jdk.toString()));
        assertEquals(bundle.toString(), Probes.jdkHome(tmp.resolve("jdk-27.jdk").toString()));
        assertEquals("", Probes.jdkHome(tmp.resolve("nowhere").toString()));
    }

    @Test
    void generatedKernelsWithLocalMemoryAndMetalKernelsAreRecognised() {
        String code = "__kernel void a(__global float *x) { __local float t[256]; }\n"
                + "kernel void b(device float* x [[buffer(0)]]) { threadgroup float t[256]; }\n"
                + "extern \"C\" __global__ void c(float *x) { }\n";
        java.util.regex.Matcher m = Adapters.KERNEL_MARKERS.matcher(code);
        int n = 0;
        while (m.find()) n++;
        assertEquals(3, n);
        // TornadoVM's signatures always carry a local-memory pointer; only array declarations count
        String metal = "kernel void MatMul_mxm(device long *_kernel_context [[buffer(0)]], threadgroup uchar *_local_region [[threadgroup(2)]], uint3 _thread_position_in_threadgroup [[thread_position_in_threadgroup]]) {\n  threadgroup_barrier(mem_flags::mem_threadgroup);\n}";
        String helper = "static inline void st(simdgroup_float8x8 m, threadgroup float *p, int base) { }";
        String opencl = "__kernel void mxm(__global long *_kernel_context, __constant uchar *_constant_region, __local uchar *_local_region, __global int *_atomics) {\n  barrier(CLK_LOCAL_MEM_FENCE);\n}";
        assertTrue(!Adapters.LOCAL_MEMORY.matcher(metal).find() && !Adapters.LOCAL_MEMORY.matcher(helper).find()
                && !Adapters.LOCAL_MEMORY.matcher(opencl).find());
        assertTrue(Adapters.LOCAL_MEMORY.matcher(metal.replace("{\n", "{\n  threadgroup float v0[256];\n")).find()); // as on an M4 Pro
        assertTrue(Adapters.LOCAL_MEMORY.matcher(opencl.replace("{\n", "{\n  __local float ul_0[256];\n")).find());
        String prelude = "static inline simdgroup_float8x8 tc_simdgroup_load(device const float *p, int base) {\n"
                + "  simdgroup_float8x8 m;\n  simdgroup_load(m, p + base);\n  return m;\n}\n";
        assertTrue(!Adapters.usesMatrixUnits(prelude + metal)); // helpers before the kernel, not used by it
        assertTrue(Adapters.usesMatrixUnits(prelude + metal.replace("{\n", "{\n  simdgroup_float8x8 acc = tc_simdgroup_load(arg1, 0);\n")));
        assertTrue(Adapters.usesMatrixUnits("extern \"C\" __global__ void k(half *a) { wmma::mma_sync(c, a, b, c); }"));
        assertTrue(Adapters.usesMatrixUnits(".entry k() {\n  wmma.mma.sync.aligned.row.col.m16n16k16.f32.f16 {%f1}, {%r1}, {%r2}, {%f1};\n}"));
        assertTrue(Adapters.usesMatrixUnits("extern \"C\" __global__ __launch_bounds__(256) void k(float *d) {\n"
                + "  acc = __builtin_amdgcn_mfma_f32_32x32x8f16(a, b, acc, 0, 0, 0);\n}")); // HIP
        // CUDA / HIP C and PTX: the local region is a shared buffer in every kernel; only other arrays count
        for (String none : List.of("extern __shared__ char _local_region[];", ".shared .align 8 .b8 _local_region[];",
                ".param .u64 .ptr .shared .align 8 kernel_param_1", "OpTypePointer Workgroup %uchar")) {
            assertTrue(!Adapters.LOCAL_MEMORY.matcher(none).find(), none);
        }
        for (String some : List.of("__shared__ float ul_0[256];", "__shared__ volatile float ul_1[64];", ".shared .align 4 .b8 ul_0[1024];")) {
            assertTrue(Adapters.LOCAL_MEMORY.matcher(some).find(), some);
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void tornadoJavaFlagsAreReadWithTheJdkTheToolkitReports() throws Exception {
        Path jdk = Files.createDirectories(tmp.resolve("jdk-25/bin")).getParent();
        Path java = Files.writeString(jdk.resolve("bin/java"), "#!/bin/sh\n");
        assertTrue(java.toFile().setExecutable(true));
        Path launcher = Files.writeString(tmp.resolve("flags-launcher.py"), // like TornadoVM's: prints the java it starts and its flags
                "import os\nh = os.environ.get('JAVA_HOME', '')\nprint(h + '/bin/java -Dhome=' + h + ' --enable-preview')\n");
        String python = Command.which("python3").map(Path::toString).orElse("");
        assumeTrue(!python.isEmpty(), "needs Python");
        assertEquals(List.of("-Dhome=" + jdk, "--enable-preview"), Launch.javaFlags(List.of(python, launcher.toString()), "", jdk.toString()));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void nsightSystemsExportsItsReportOnce() throws Exception {
        Tools.Status nsys = env.tools.get("nsight-systems");
        assumeTrue(nsys != null, "no nsight-systems tool entry");
        nsys.installed = true;
        nsys.path = DATA.resolve("fake_nsys.py").toString();
        Session s = runner.start(asLinux(env), app(), env.target("ptx:2:0"), List.of("tornado-profiler", "nsight-systems"), true);
        assertEquals(Session.COMPLETED, s.status(), s.message());
        assertEquals("matrixMultiplication", s.summaries().at("/nsight-systems/kernels/0/name").asText());
        assertTrue(s.passes().get(1).get("command").toString().contains("\"--wait=primary\""), s.passes().get(1).toString());
        assertTrue(s.passes().get(1).get("command").toString().contains("\"-t\",\"cuda,nvtx\","), s.passes().get(1).toString()); // no osrt by default
        assertEquals(800_000.0, s.summaries().at("/nsight-systems/metrics").path("[CUDA memcpy Host-to-Device] (ns)").asDouble());
        Path calls = runner.store.path(s.id()).resolve("pass-2/nsys-stats-calls.log");
        assertEquals(List.of("--force-export=true cuda_gpu_kern_sum cuda_gpu_mem_time_sum"), Files.readAllLines(calls)); // one export
    }

    @Test
    void theNvidiaGpuStateIsParsedFromNvidiaSmi() throws Exception {
        JsonNode gpu = GpuState.parse(Files.readString(DATA.resolve("nvidia_smi_q.txt"))).get(0);
        assertEquals("NVIDIA GeForce RTX 5080 Laptop GPU", gpu.get("name").asText());
        assertEquals("P4", gpu.get("pstate").asText());
        assertEquals(1492.0, gpu.get("sm_clock_mhz").asDouble());
        assertEquals(3090.0, gpu.get("sm_clock_max_mhz").asDouble());
        assertEquals(21.63, gpu.get("power_w").asDouble());
        assertEquals(80.0, gpu.get("power_limit_w").asDouble());
        assertEquals(71.0, gpu.get("temperature_c").asDouble());
        assertEquals(7261.02, gpu.at("/throttle_counters_s/sw_thermal").asDouble());
        assertEquals("[\"SW Thermal Slowdown\"]", gpu.get("active_reasons").toString());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aRunRecordsTheGpuStateAndHowLongItWasHeldBack(@TempDir Path tmp) throws Exception {
        Path fake = DATA.resolve("fake_nvidia_smi.py");
        System.setProperty("tornado.perf.nvidiaSmi", fake.toString());
        try {
            Session hot = runner.start(env, app(), env.target("ptx:2:0"), List.of("tornado-profiler"), true);
            JsonNode gpu = hot.json().at("/environment/gpu");
            assertEquals(1492.0, gpu.at("/before/0/sm_clock_mhz").asDouble(), hot.json().toString());
            assertEquals("{\"sw_thermal\":2.0}", gpu.get("counters_s").toString());
            // held back while busy: from the samples, not the counters
            assertEquals(1, gpu.get("throttled_s").size(), gpu.toString());
            assertTrue(gpu.at("/throttled_s/sw_thermal").asDouble() >= 0.5, gpu.toString());
            assertEquals(1492.0, gpu.at("/sampled/busy_sm_clock_mhz").asDouble());
            assertEquals(3090.0, gpu.at("/sampled/sm_clock_max_mhz").asDouble());
            Session onCpu = runner.start(env, app(), env.target("opencl:1:1"), List.of("tornado-profiler"), true);
            assertTrue(!onCpu.json().path("environment").has("gpu")); // not an NVIDIA device
            // a laptop's counters grow while the GPU idles: an idle GPU is not "held back"
            System.setProperty("tornado.perf.nvidiaSmi", wrapper(tmp, "idle", "FAKE_SMI_IDLE=1", fake).toString());
            Session idle = runner.start(env, app(), env.target("ptx:2:0"), List.of("tornado-profiler"), true);
            assertEquals("{}", idle.json().at("/environment/gpu/throttled_s").toString());
            assertEquals(0.0, idle.json().at("/environment/gpu/sampled/busy_s").asDouble());
            System.setProperty("tornado.perf.nvidiaSmi", wrapper(tmp, "old", "FAKE_SMI_OLD_DRIVER=1", fake).toString());
            Session old = runner.start(env, app(), env.target("ptx:2:0"), List.of("tornado-profiler"), true);
            assertTrue(old.json().at("/environment/gpu/throttled_s").has("sw_thermal"), old.json().at("/environment/gpu").toString());
            double held = gpu.at("/throttled_s/sw_thermal").asDouble();
            JsonNode d = Comparison.diff(idle, hot);
            assertEquals("{\"after\":{\"sw_thermal\":" + held + "}}", d.get("gpu_throttled_s").toString());
            assertEquals(1492.0, d.at("/gpu_state/after/busy_sm_clock_mhz").asDouble());
            assertTrue(d.get("summary").asText().contains("The GPU worked in a different state in the two runs (before: not held back, 80 W limit; "
                    + "after: thermal slowdown " + PyFormat.fixed(held, 1) + " s, 1492 of 3090 MHz while busy, 80 W limit)"), d.toString());
            // held back the same way in both runs (a laptop GPU at its power limit): the same state, nothing to say
            JsonNode same = Comparison.diff(old, hot);
            assertTrue(!same.has("gpu_state") && !same.has("gpu_throttled_s") && !same.get("summary").asText().contains("GPU"), same.toString());
            assertTrue(!Comparison.diff(idle, idle).has("gpu_state"));
        } finally {
            System.setProperty("tornado.perf.nvidiaSmi", "none"); // as the build sets it: not the machine's
        }
    }

    /** A stand-in nvidia-smi that runs the fake with one environment variable set. */
    static Path wrapper(Path dir, String name, String assignment, Path fake) throws Exception {
        Path w = dir.resolve("nvidia-smi-" + name);
        Files.writeString(w, "#!/bin/sh\nexport " + assignment + "\nexec \"" + fake + "\" \"$@\"\n");
        w.toFile().setExecutable(true);
        return w;
    }

    @Test
    void aDiffOfAFailedRunSaysSo() throws Exception {
        Session good = runner.start(env, app(), env.target("ptx:2:0"), List.of("tornado-profiler"), true);
        RunConfig failing = app();
        failing.appArgs = new ArrayList<>(List.of("--fail"));
        Session bad = runner.start(env, failing, env.target("ptx:2:0"), List.of("tornado-profiler"), true);
        assertEquals("failed", bad.status());
        JsonNode d = Comparison.diff(good, bad);
        assertTrue(bad.message().contains("Last output:")); // the session keeps the program's output; diff gives only the cause
        String cause = bad.message().split(" Last output:", 2)[0];
        assertEquals("failed", d.at("/unfinished/after/status").asText(), d.toString());
        assertEquals(cause, d.at("/unfinished/after/message").asText());
        assertEquals("[]", d.get("rows").toString());
        assertEquals("[]", d.get("tasks").toString());
        assertEquals("The after session " + bad.id() + " failed: " + cause + " Nothing to compare: run it again.", d.get("summary").asText());
        assertTrue(!Comparison.diff(good, good).has("unfinished"));
    }

    @Test
    void aDiffSaysWhenTheRunsUsedDifferentToolOptions() throws Exception {
        Session plain = runner.start(env, app(), env.target("ptx:2:0"), List.of("tornado-profiler"), true);
        RunConfig withOptions = app();
        withOptions.toolOptions = (com.fasterxml.jackson.databind.node.ObjectNode) Json.parse(
                "{\"nsight-systems\": {\"trace\": \"cuda,nvtx,osrt\"}, \"jfr\": {\"settings\": \"default\"}}");
        Session traced = runner.start(env, withOptions, env.target("ptx:2:0"), List.of("tornado-profiler"), true);
        JsonNode d = Comparison.diff(plain, traced);
        assertEquals("{\"before\":[],\"after\":[\"jfr.settings=default\",\"nsight-systems.trace=cuda,nvtx,osrt\"]}", d.get("tool_options").toString());
        assertTrue(d.get("summary").asText().endsWith("The runs used different tool options (before: none; after: jfr.settings=default, "
                + "nsight-systems.trace=cuda,nvtx,osrt): they change what the profilers record and their overhead, so compare runs made "
                + "with the same options."), d.toString());
        assertTrue(!Comparison.diff(traced, traced).has("tool_options"));
    }

    /** "tornado-perf run ... -- MatMul.java" in the program's folder: a file name without a folder. */
    @Test
    void aSourceFileInTheCurrentFolder() throws Exception {
        String stem = "BareFile" + ProcessHandle.current().pid();
        Path source = Path.of(stem + ".java"), cls = Path.of(stem + ".class");  // relative to the tests' folder
        try {
            Files.writeString(source, "public class " + stem + " { public static void main(String[] a) {} }");
            RunConfig c = new RunConfig();
            c.mode = "file";
            c.launcher = "plain";
            c.javaFile = source.toString();
            RunConfig out = Launch.prepareJavaFile(c, env);
            assertEquals(stem, out.mainClass);
            Path compiled = Path.of(out.classpath.split(java.io.File.pathSeparator)[0]).resolve(cls);
            assertTrue(Files.isRegularFile(compiled), out.classpath);
            // older TornadoVM needs the names of local variables to compile a kernel (javac -g)
            assertTrue(new String(Files.readAllBytes(compiled), java.nio.charset.StandardCharsets.ISO_8859_1).contains("LocalVariableTable"));
            Files.copy(compiled, cls);
            c.javaFile = cls.toString();
            out = Launch.prepareJavaFile(c, env);
            assertEquals(stem, out.mainClass);
            assertEquals(Path.of("").toAbsolutePath().toString(), out.classpath);
        } finally {
            Files.deleteIfExists(source);
            Files.deleteIfExists(cls);
        }
    }
}
