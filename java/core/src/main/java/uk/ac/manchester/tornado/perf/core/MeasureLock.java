// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * One measurement at a time (a port of measure_lock.py): runs on the same machine disturb each other's numbers.
 * Every process that records into a session folder (the desktop app, the command line, agent servers, either
 * edition) takes this lock for the duration of a run.
 *
 * <p>An operating-system file lock on {@code <sessions>/.measure.lock}, released when the process ends, even by a
 * crash. {@link FileChannel#lock} takes POSIX record locks on Linux and macOS, the kind the Python edition takes
 * with {@code fcntl.lockf}, so both editions exclude each other. {@code .measure.lock.json} says who holds it.
 *
 * <p>A second lock is machine-wide, for processes with different session folders (other users, other settings
 * files): {@code /tmp/tornado-perf-measure.lock} ({@code %ProgramData%\tornado-perf\measure.lock} on Windows),
 * writable for everyone. The system property {@code tornado.perf.machineLock}, else the environment variable
 * {@code TORNADO_PERF_MACHINE_LOCK}, names another file, or turns it off when empty. The folder lock is taken first.
 */
public final class MeasureLock {
    public static final String LOCK_FILE = ".measure.lock";
    public static final String INFO_FILE = ".measure.lock.json";
    /**
     * A file lock does not exclude the threads of one process (Java throws instead): a permit per file for those. Not
     * reentrant on purpose: on POSIX, closing any channel of the file would release the process's lock on it, so a
     * second channel is never opened while the lock is held.
     */
    private static final Map<String, Semaphore> THREAD_LOCKS = new ConcurrentHashMap<>();

    /** The machine-wide lock file, or null when it is turned off. */
    public static Path machineLockPath() {
        String given = System.getProperty("tornado.perf.machineLock");
        if (given == null) given = System.getenv("TORNADO_PERF_MACHINE_LOCK");
        if (given != null) return given.isBlank() ? null : Path.of(given);
        if (Command.IS_WINDOWS) {
            String data = System.getenv("ProgramData");
            return Path.of(data == null || data.isEmpty() ? "C:\\ProgramData" : data, "tornado-perf", "measure.lock");
        }
        return Path.of("/tmp/tornado-perf-measure.lock");
    }

    /** One lock file and the file that says who holds it. */
    static final class Part {
        final Path path, info;
        final boolean shared;
        FileChannel channel;
        FileLock lock;
        Semaphore threadLock;

        Part(Path path, Path info, boolean shared) {
            this.path = path;
            this.info = info;
            this.shared = shared;
        }

        ObjectNode holder() {
            try {
                JsonNode n = Json.read(info);
                return n instanceof ObjectNode o ? o : Json.object();
            } catch (IOException | RuntimeException e) {
                return Json.object();
            }
        }

        void share(Path p) {
            if (!shared || Command.IS_WINDOWS) return;
            try {
                Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rw-rw-rw-"));
            } catch (IOException | UnsupportedOperationException | SecurityException ignored) {
                // only its creator can change the mode
            }
        }

        boolean acquire(String sessionId, boolean wait, Consumer<ObjectNode> onWait, BooleanSupplier cancelled) {
            try {
                Files.createDirectories(path.getParent());
            } catch (IOException e) {
                return true;  // no folder to lock in: measure anyway
            }
            Semaphore tl = THREAD_LOCKS.computeIfAbsent(path.toAbsolutePath().normalize().toString(), k -> new Semaphore(1));
            try {
                while (!tl.tryAcquire(250, TimeUnit.MILLISECONDS)) {
                    if (!wait || cancelled.getAsBoolean()) return false;
                    onWait.accept(holder());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            try {
                FileChannel ch = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.READ);
                share(path);
                FileLock fl;
                while (true) {
                    try {
                        fl = ch.tryLock();
                    } catch (OverlappingFileLockException e) {
                        fl = null;
                    }
                    if (fl != null) break;
                    if (!wait || cancelled.getAsBoolean()) {
                        ch.close();
                        tl.release();
                        return false;
                    }
                    onWait.accept(holder());
                    Thread.sleep(250);
                }
                channel = ch;
                lock = fl;
                threadLock = tl;
            } catch (IOException e) {
                tl.release();
                return true;  // e.g. another user's lock file that is not writable, or no locks here: measure anyway
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                tl.release();
                return false;
            }
            try {
                ObjectNode o = Json.object();
                o.put("pid", ProcessHandle.current().pid()).put("host", host()).put("session", sessionId)
                        .put("since", OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
                Files.writeString(info, Json.compact(o));
                share(info);
            } catch (IOException ignored) {
                // who holds it is only for messages
            }
            return true;
        }

        void release() {
            if (channel == null) return;
            try {
                if (holder().path("pid").asLong(-1) == ProcessHandle.current().pid()) Files.deleteIfExists(info);
            } catch (IOException ignored) {
                // only for messages
            }
            try {
                lock.release();
                channel.close();
            } catch (IOException ignored) {
                // closing the channel releases the lock anyway
            }
            channel = null;
            lock = null;
            threadLock.release();
            threadLock = null;
        }
    }

    private final Path root;
    private final List<Part> parts = new ArrayList<>();
    private final List<Part> held = new ArrayList<>();

    public MeasureLock(Path sessionsRoot) {
        this.root = sessionsRoot;
        Path folder = sessionsRoot.resolve(LOCK_FILE);
        parts.add(new Part(folder, sessionsRoot.resolve(INFO_FILE), false));
        Path machine = machineLockPath();
        if (machine != null && !machine.toAbsolutePath().normalize().equals(folder.toAbsolutePath().normalize())) {
            parts.add(new Part(machine, machine.resolveSibling(machine.getFileName() + ".json"), true));
        }
    }

    /** Who holds the lock: {pid, host, session, since}, or an empty object. */
    public ObjectNode holder() {
        for (Part p : parts) {
            ObjectNode h = p.holder();
            if (!h.isEmpty()) return h;
        }
        return Json.object();
    }

    /**
     * Take the folder's lock, then the machine's, waiting while someone else measures unless {@code wait} is false.
     * Returns false when they were not taken: not waiting, or {@code cancelled} while waiting. {@code onWait} is told
     * once who is measuring.
     */
    public boolean acquire(String sessionId, boolean wait, Consumer<ObjectNode> onWait, BooleanSupplier cancelled) {
        boolean[] told = {false};
        Consumer<ObjectNode> tell = h -> {
            if (onWait != null && !told[0]) {
                told[0] = true;
                onWait.accept(h);
            }
        };
        for (Part p : parts) {
            if (!p.acquire(sessionId, wait, tell, cancelled)) {
                release();
                return false;
            }
            held.add(p);
        }
        return true;
    }

    public void release() {
        for (int i = held.size() - 1; i >= 0; i--) held.get(i).release();
        held.clear();
    }

    /** Who is measuring now (an empty object when unknown), or null when nobody is. */
    public ObjectNode busy() {
        if (acquire("", false, null, () -> true)) {
            release();
            return null;
        }
        return holder();
    }

    static String host() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (IOException e) {
            return "";
        }
    }

    /** How busy the machine is just before a measurement ({load1, cpus}), or null where there is no load average. */
    public static ObjectNode machineLoad() {
        double load = ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage();
        if (load < 0) return null;
        ObjectNode o = Json.object();
        o.put("load1", Math.round(load * 100) / 100.0).put("cpus", Runtime.getRuntime().availableProcessors());
        return o;
    }
}
