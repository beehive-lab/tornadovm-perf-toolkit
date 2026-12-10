// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** One measurement at a time, across threads, processes and both editions. */
class MeasureLockTest {
    static final Path PY_SRC = Path.of(System.getProperty("user.dir")).resolve("../../packages/tornado-perf-core/src").normalize();

    @TempDir
    Path tmp;

    @Test
    void oneHolderAtATime() {
        MeasureLock first = new MeasureLock(tmp);
        assertNull(first.busy());
        assertTrue(first.acquire("s1", false, null, () -> false));
        ObjectNode holder = new MeasureLock(tmp).busy();
        assertNotNull(holder);
        assertEquals("s1", holder.path("session").asText());
        assertEquals(ProcessHandle.current().pid(), holder.path("pid").asLong());
        assertFalse(new MeasureLock(tmp).acquire("s2", false, null, () -> false));
        assertNotNull(new MeasureLock(tmp).busy(), "probing must not release the holder's lock");
        first.release();
        assertNull(new MeasureLock(tmp).busy());
        assertFalse(Files.exists(tmp.resolve(MeasureLock.INFO_FILE)));
    }

    /** The Python edition uses the same machine-wide lock as this JVM. */
    static void machineLockFor(ProcessBuilder pb) {
        Path machine = MeasureLock.machineLockPath();
        pb.environment().put("TORNADO_PERF_MACHINE_LOCK", machine == null ? "" : machine.toString());
    }

    static Optional<String> python() {
        return Command.which("python3").or(() -> Command.which("python")).map(Path::toString);
    }

    /** A Python edition process that holds the lock of {@code root} until it is killed. */
    static Process pythonHolder(Path root, String session) throws Exception {
        String code = "import sys, time; from pathlib import Path; from tornado_perf_core.measure_lock import MeasureLock; "
                + "lock = MeasureLock(Path(sys.argv[1])); lock.acquire(sys.argv[2]); print('locked', flush=True); time.sleep(60)";
        ProcessBuilder pb = new ProcessBuilder(python().orElseThrow(), "-c", code, root.toString(), session);
        pb.environment().put("PYTHONPATH", PY_SRC.toString());
        machineLockFor(pb);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String line = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)).readLine();
        assumeTrue("locked".equals(line), "the Python edition is not importable here: " + line);
        return p;
    }

    @Test
    void theMachineLockSpansSessionFolders() {
        MeasureLock mine = new MeasureLock(tmp.resolve("mine")), theirs = new MeasureLock(tmp.resolve("theirs"));
        assertNotNull(MeasureLock.machineLockPath(), "the tests set tornado.perf.machineLock");
        assertTrue(mine.acquire("s1", false, null, () -> false));
        try {
            ObjectNode holder = theirs.busy();
            assertNotNull(holder);
            assertEquals("s1", holder.path("session").asText());
            assertFalse(theirs.acquire("s2", false, null, () -> false));
        } finally {
            mine.release();
        }
        assertNull(theirs.busy());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void bothEditionsExcludeEachOther() throws Exception {
        assumeTrue(python().isPresent(), "needs Python");
        Process py = pythonHolder(tmp, "from-python");
        try {
            ObjectNode holder = new MeasureLock(tmp).busy();
            assertNotNull(holder, "Java must see the lock the Python edition holds");
            assertEquals("from-python", holder.path("session").asText());
        } finally {
            py.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
        }
        assertNull(new MeasureLock(tmp).busy(), "the lock goes with the process");
        MeasureLock mine = new MeasureLock(tmp);
        assertTrue(mine.acquire("from-java", false, null, () -> false));
        try {
            ProcessBuilder pb = new ProcessBuilder(python().orElseThrow(), "-c", "import sys; from pathlib import Path; "
                    + "from tornado_perf_core.measure_lock import MeasureLock; print(MeasureLock(Path(sys.argv[1])).busy())",
                    tmp.toString());
            pb.environment().put("PYTHONPATH", PY_SRC.toString());
            machineLockFor(pb);
            Process p = pb.redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor(30, TimeUnit.SECONDS);
            assertTrue(out.contains("from-java"), "Python must see the lock Java holds: " + out);
        } finally {
            mine.release();
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aRunWaitsForAnotherProcess() throws Exception {
        assumeTrue(python().isPresent(), "needs Python");
        Path bin = Files.createDirectories(tmp.resolve("sdk/bin"));
        for (String f : List.of("devices_mixed.txt", "bytecodes.txt")) Files.copy(RunnerTest.DATA.resolve(f), bin.resolve(f));
        Files.copy(RunnerTest.DATA.resolve("fake_tornado.py"), bin.resolve("tornado.py"));
        Settings settings = new Settings();
        settings.tornadoSdk = tmp.resolve("sdk").toString();
        Environment env = Environment.discover(settings);
        SessionStore store = new SessionStore(tmp.resolve("sessions"));
        Runner runner = new Runner(store);
        Process py = pythonHolder(store.root(), "someone-else");
        Session s;
        try {
            RunConfig c = new RunConfig();
            c.classpath = tmp.toString();
            c.mainClass = "demo.Main";
            s = runner.start(env, c, env.target("spirv:0:0"), List.of("tornado-profiler"), false);
            Thread.sleep(1500);
            Session waiting = store.get(s.id());
            assertEquals(Session.PENDING, waiting.status());
            assertTrue(waiting.message().contains("someone-else"), waiting.message());
        } finally {
            py.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
        }
        Session done = runner.waitFor(s.id());
        assertEquals(Session.COMPLETED, done.status(), done.message());
        assertEquals("", done.message());
        if (MeasureLock.machineLoad() != null) assertTrue(done.json().path("environment").has("load"));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void perDeviceLocksLetOtherDevicesMeasureAndDiffSaysSo() throws Exception {
        assumeTrue(python().isPresent(), "needs Python");
        MeasureLock a = new MeasureLock(tmp, "cuda:0:0"), b = new MeasureLock(tmp, "cuda:0:1");
        assertTrue(a.acquire("s1", false, null, () -> true));
        try {
            assertFalse(b.acquire("s2", false, null, () -> true)); // the default: one measurement on the machine
        } finally {
            a.release();
        }
        System.setProperty("tornado.perf.lockScope", "device");
        try {
            a = new MeasureLock(tmp, "cuda:0:0");
            b = new MeasureLock(tmp, "cuda:0:1");
            assertEquals(".measure-cuda-0-0.lock", a.folder.getFileName().toString());
            assertTrue(a.acquire("s1", false, null, () -> true) && b.acquire("s2", false, null, () -> true));
            try {
                assertFalse(new MeasureLock(tmp, "cuda:0:0").acquire("s3", false, null, () -> true)); // one per device
                assertEquals("[{\"device\":\"cuda-0-1\",\"session\":\"s2\"}]", a.others("s1").toString());
            } finally {
                a.release();
                b.release();
            }
            assertTrue(a.others("s1").isEmpty());

            // looking neither takes a lock nor writes who holds it
            MeasureLock mine = new MeasureLock(tmp, "cuda:0:0"), free = new MeasureLock(tmp, "cuda:0:1");
            assertTrue(mine.acquire("s1", false, null, () -> true));
            try {
                Path freeInfo = tmp.resolve(".measure-cuda-0-1.lock.json"), mineInfo = tmp.resolve(".measure-cuda-0-0.lock.json");
                assertNull(free.busy());
                assertFalse(Files.exists(freeInfo));
                String before = Files.readString(mineInfo);
                assertEquals("[{\"device\":\"cuda-0-0\",\"session\":\"s1\"}]", free.others("s2").toString());
                assertEquals(before, Files.readString(mineInfo));
            } finally {
                mine.release();
            }

            // a recording of an app may run on any device: it waits for a profile on one, and keeps profiles off all
            MeasureLock gpu = new MeasureLock(tmp, "cuda:0:0");
            assertTrue(gpu.acquire("profile", false, null, () -> true));
            try {
                assertFalse(new MeasureLock(tmp, "", List.of("cuda:0:0", "cuda:0:1", "java")).acquire("recording", false, null, () -> true));
            } finally {
                gpu.release();
            }
            MeasureLock recording = new MeasureLock(tmp, "", List.of("cuda:0:0", "cuda:0:1", "java"));
            assertTrue(recording.acquire("recording", false, null, () -> true));
            try {
                assertFalse(new MeasureLock(tmp, "cuda:0:1").acquire("profile", false, null, () -> true));
                assertTrue(recording.others("recording").isEmpty()); // its own locks are not other devices
            } finally {
                recording.release();
            }

            Path bin = Files.createDirectories(tmp.resolve("sdk/bin"));
            for (String f : List.of("devices_mixed.txt", "bytecodes.txt")) Files.copy(RunnerTest.DATA.resolve(f), bin.resolve(f));
            Files.copy(RunnerTest.DATA.resolve("fake_tornado.py"), bin.resolve("tornado.py"));
            Settings settings = new Settings();
            settings.tornadoSdk = tmp.resolve("sdk").toString();
            Environment env = Environment.discover(settings);
            SessionStore store = new SessionStore(tmp.resolve("sessions"));
            Runner runner = new Runner(store);
            RunConfig c = new RunConfig();
            c.classpath = tmp.toString();
            c.mainClass = "demo.Main";
            Session alone = runner.start(env, c, env.target("ptx:2:0"), List.of("tornado-profiler"), true);
            MeasureLock other = new MeasureLock(store.root(), "opencl:1:0"); // another process on another GPU
            assertTrue(other.acquire("someone-else", false, null, () -> true));
            Session beside;
            try {
                beside = runner.start(env, c, env.target("ptx:2:0"), List.of("tornado-profiler"), true);
            } finally {
                other.release();
            }
            assertEquals(Session.COMPLETED, beside.status(), beside.message());
            assertEquals("device", beside.json().at("/environment/lock").asText());
            assertEquals("opencl-1-0", beside.json().at("/environment/concurrent/0/device").asText());
            assertFalse(alone.json().path("environment").has("concurrent"));
            ObjectNode d = Comparison.diff(alone, beside);
            assertTrue(d.get("summary").asText().endsWith("Measured while other devices were measuring (after: opencl-1-0): they share "
                    + "the CPU, memory and PCIe, so the numbers may be disturbed."), d.get("summary").asText());
            assertFalse(Comparison.diff(alone, alone).has("concurrent"));
        } finally {
            System.clearProperty("tornado.perf.lockScope");
        }
    }

    @Test
    void aMeasurementThatStartedAndEndedInsideARunIsRecorded() throws Exception {
        // rog: CUDA on the RTX 5080 ran from 20:37:39 to 20:38:10, HIP on the Radeon 890M from 20:37:43 to 20:37:58. The HIP run
        // saw CUDA's lock; the CUDA run saw nothing, looking only at its start and end. The overlap log tells it.
        System.setProperty("tornado.perf.lockScope", "device");
        try {
            // an old run that crashed (a start, no end, its lock free) is not concurrent with anything later
            Files.writeString(tmp.resolve(MeasureLock.OVERLAP_LOG), "{\"device\":\"opencl-1-0\",\"session\":\"crashed\",\"start\":1.0}\n");
            MeasureLock cuda = new MeasureLock(tmp, "cuda:0:0");
            assertTrue(cuda.acquire("cuda-run", false, null, () -> true));
            try {
                assertTrue(cuda.others("cuda-run").isEmpty(), cuda.others("cuda-run").toString());
                MeasureLock hip = new MeasureLock(tmp, "hip:0:0");
                assertTrue(hip.acquire("hip-run", false, null, () -> true));
                assertEquals("[{\"device\":\"cuda-0-0\",\"session\":\"cuda-run\"}]", hip.others("hip-run").toString());
                hip.release(); // ended before the CUDA run: its lock is free again
                // a run of the other edition, started and ended in between (the same log format)
                double now = System.currentTimeMillis() / 1000.0;
                Files.writeString(tmp.resolve(MeasureLock.OVERLAP_LOG), "{\"device\":\"opencl-0-0\",\"session\":\"py-run\",\"start\":" + now
                        + "}\n{\"device\":\"opencl-0-0\",\"session\":\"py-run\",\"end\":" + now + "}\n", java.nio.file.StandardOpenOption.APPEND);
                assertEquals("[{\"device\":\"hip-0-0\",\"session\":\"hip-run\"}, {\"device\":\"opencl-0-0\",\"session\":\"py-run\"}]",
                        cuda.others("cuda-run").toString());
            } finally {
                cuda.release();
            }
            MeasureLock later = new MeasureLock(tmp, "cuda:0:0"); // a run after all of them: nothing overlapped it
            assertTrue(later.acquire("later-run", false, null, () -> true));
            try {
                assertTrue(later.others("later-run").isEmpty(), later.others("later-run").toString());
            } finally {
                later.release();
            }
            List<String> lines = Files.readAllLines(tmp.resolve(MeasureLock.OVERLAP_LOG));
            assertTrue(lines.get(lines.size() - 1).matches("\\{\"device\":\"cuda-0-0\",\"session\":\"later-run\",\"end\":[0-9.]+}"), lines.toString());
        } finally {
            System.clearProperty("tornado.perf.lockScope");
        }
    }

    @Test
    void withoutPerDeviceLocksNothingIsLogged() {
        MeasureLock lock = new MeasureLock(tmp, "cuda:0:0");
        assertTrue(lock.acquire("run", false, null, () -> true));
        lock.release();
        assertFalse(Files.exists(tmp.resolve(MeasureLock.OVERLAP_LOG)));
    }
}
