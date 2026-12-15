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
 * One measurement at a time: runs on the same machine disturb each other's numbers.
 * Every process that records into a session folder (the desktop app, the command line, agent servers, either
 * edition) takes this lock for the duration of a run.
 *
 * <p>An operating-system file lock on {@code <sessions>/.measure.lock}, released when the process ends, even by a
 * crash. {@link FileChannel#lock} takes POSIX record locks on Linux and macOS (as {@code fcntl.lockf} does), so
 * other tools that lock the file the same way exclude it too. {@code .measure.lock.json} says who holds it.
 *
 * <p>A second lock is machine-wide, for processes with different session folders (other users, other settings
 * files): {@code /tmp/tornado-perf-measure.lock} ({@code %ProgramData%\tornado-perf\measure.lock} on Windows),
 * writable for everyone. The system property {@code tornado.perf.machineLock}, else the environment variable
 * {@code TORNADO_PERF_MACHINE_LOCK}, names another file, or turns it off when empty. The folder lock is taken first.
 *
 * <p>{@code TORNADO_PERF_LOCK_SCOPE=device} (or the system property {@code tornado.perf.lockScope}; opt-in, for machines
 * with several GPUs) takes both locks per device instead ({@code .measure-cuda-0-0.lock},
 * {@code /tmp/tornado-perf-measure-cuda-0-0.lock}): runs on different devices then measure at the same time. They still
 * share the CPU, memory and PCIe, so each session records the measurements that overlapped it
 * ({@code environment.concurrent}) and diff says so.
 */
public final class MeasureLock {
    public static final String LOCK_FILE = ".measure.lock";
    /** Per-device measurements write {device, session, start} and {..., end} here, so a run also learns of one that started and
     *  finished while it ran (a lock only shows who measures at the moment it is looked at). */
    public static final String OVERLAP_LOG = ".measure-overlaps.jsonl";
    static final double OVERLAP_KEEP_S = 24 * 3600;
    static final long OVERLAP_MAX_BYTES = 256 * 1024;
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

    /** machine (the default): one measurement at a time on this machine; device: one per device. */
    public static String lockScope() {
        String given = System.getProperty("tornado.perf.lockScope");
        if (given == null) given = System.getenv("TORNADO_PERF_LOCK_SCOPE");
        return given != null && given.strip().equalsIgnoreCase("device") ? "device" : "machine";
    }

    static String deviceName(String device) {
        String name = (device == null ? "" : device).replaceAll("[^A-Za-z0-9_.]+", "-").replaceAll("^-+|-+$", "");
        return name.isEmpty() ? "host" : name;
    }

    static Path withDevice(Path path, String device) {
        String name = path.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name, suffix = dot > 0 ? name.substring(dot) : "";
        return path.resolveSibling(stem + "-" + device + suffix);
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
                Log.swallowed(ignored);
                // only its creator can change the mode
            }
        }

        /**
         * Is someone measuring? Without waiting, keeping the lock or writing who holds it: null when free, else the holder (an
         * empty object when it does not say). A lock file this user cannot open (another user's) is judged by its holder file,
         * which a holder removes when it releases the lock.
         */
        ObjectNode probe() {
            Semaphore tl = THREAD_LOCKS.computeIfAbsent(path.toAbsolutePath().normalize().toString(), k -> new Semaphore(1));
            if (!tl.tryAcquire()) return holder(); // a thread of this process holds it
            try {
                FileChannel ch;
                try {
                    ch = FileChannel.open(path, StandardOpenOption.WRITE, StandardOpenOption.READ);
                } catch (java.nio.file.NoSuchFileException e) {
                    return null;
                } catch (IOException | RuntimeException e) {
                    ObjectNode h = holder();
                    return h.isEmpty() ? null : live(h);
                }
                try (ch) {
                    FileLock fl;
                    try {
                        fl = ch.tryLock();
                    } catch (OverlappingFileLockException e) {
                        fl = null;
                    }
                    if (fl != null) {
                        fl.release();
                        return null;
                    }
                    return live(holder());
                }
            } catch (IOException e) {
                return live(holder());
            } finally {
                tl.release();
            }
        }

        /**
         * The holder, or null when it is a process of this machine that has exited: Windows frees a dead process's file
         * locks some time after it ends, and until then the lock only looks held.
         */
        static ObjectNode live(ObjectNode holder) {
            long pid = holder.path("pid").asLong(-1);
            if (pid <= 0 || !holder.path("host").asText().equals(host())) return holder;
            return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) ? holder : null;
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
                Log.swallowed(ignored);
                // who holds it is only for messages
            }
            return true;
        }

        void release() {
            if (channel == null) return;
            try {
                if (holder().path("pid").asLong(-1) == ProcessHandle.current().pid()) Files.deleteIfExists(info);
            } catch (IOException ignored) {
                Log.swallowed(ignored);
                // only for messages
            }
            try {
                lock.release();
                channel.close();
            } catch (IOException ignored) {
                Log.swallowed(ignored);
                // closing the channel releases the lock anyway
            }
            channel = null;
            lock = null;
            threadLock.release();
            threadLock = null;
        }
    }

    private final Path root;
    /** The device of a per-device lock ("" with the machine-wide lock). */
    public final String device;
    final Path folder, machine;
    private final List<Part> parts = new ArrayList<>();
    private final List<Part> held = new ArrayList<>();
    /** While held with a device: whose measurement, since when (epoch s). */
    private String session = "";
    private double since;

    public MeasureLock(Path sessionsRoot) {
        this(sessionsRoot, "");
    }

    /** {@code device}: a target key; "" for recordings of apps (the "host" lock with per-device locks). */
    public MeasureLock(Path sessionsRoot, String device) {
        this(sessionsRoot, device, null);
    }

    /**
     * With per-device locks, a recording of an app ({@code device} "") runs on whatever device the app picks: with
     * {@code devices}, the machine's device keys, it takes the "host" lock and every device's, in a fixed order (runs that take
     * one device never deadlock with it).
     */
    public MeasureLock(Path sessionsRoot, String device, List<String> devices) {
        this.root = sessionsRoot;
        this.device = lockScope().equals("device") ? deviceName(device) : "";
        Path base = machineLockPath();
        this.folder = this.device.isEmpty() ? sessionsRoot.resolve(LOCK_FILE) : withDevice(sessionsRoot.resolve(LOCK_FILE), this.device);
        this.machine = base == null || this.device.isEmpty() ? base : withDevice(base, this.device);
        pair(folder, machine);
        if (this.device.equals("host") && devices != null) {
            java.util.TreeSet<String> names = new java.util.TreeSet<>();
            for (String d : devices) names.add(deviceName(d));
            names.remove("host");
            for (String name : names) pair(withDevice(sessionsRoot.resolve(LOCK_FILE), name), base == null ? null : withDevice(base, name));
        }
        for (Part p : parts) own.add(p.path.toAbsolutePath().normalize());
    }

    private final java.util.Set<Path> own = new java.util.HashSet<>();

    private void pair(Path f, Path m) {
        parts.add(new Part(f, f.resolveSibling(f.getFileName() + ".json"), false));
        if (m != null && !m.toAbsolutePath().normalize().equals(f.toAbsolutePath().normalize())) {
            parts.add(new Part(m, m.resolveSibling(m.getFileName() + ".json"), true));
        }
    }

    /**
     * With per-device locks: the measurements running now on other devices ({device, session}), sorted. Empty with the
     * machine-wide lock, where nothing else measures at the same time.
     */
    public List<ObjectNode> others(String sessionId) {
        List<ObjectNode> out = new ArrayList<>();
        if (device.isEmpty()) return out;
        List<Path> candidates = new ArrayList<>();
        Path base = machineLockPath();
        for (Path[] dirAndBase : new Path[][]{{root, root.resolve(LOCK_FILE)}, {base == null ? null : base.getParent(), base}}) {
            if (dirAndBase[0] == null || dirAndBase[1] == null || !Files.isDirectory(dirAndBase[0])) continue;
            String name = dirAndBase[1].getFileName().toString();
            int dot = name.lastIndexOf('.');
            String stem = dot > 0 ? name.substring(0, dot) : name, suffix = dot > 0 ? name.substring(dot) : "";
            try (var files = Files.list(dirAndBase[0])) {
                files.filter(f -> {
                    String n = f.getFileName().toString();
                    return n.startsWith(stem + "-") && n.endsWith(suffix) && n.length() > stem.length() + 1 + suffix.length();
                }).forEach(f -> candidates.add(f));
            } catch (IOException ignored) {
                Log.swallowed(ignored);
                // nothing to look at
            }
        }
        java.util.TreeMap<String, ObjectNode> found = new java.util.TreeMap<>();
        for (Path path : candidates) {
            Path abs = path.toAbsolutePath().normalize();
            if (own.contains(abs)) continue;
            String n = path.getFileName().toString();
            String stemName = n.substring(0, n.lastIndexOf('.') > 0 ? n.lastIndexOf('.') : n.length());
            String dev = stemName.contains("-measure-") ? stemName.substring(stemName.indexOf("-measure-") + 9) : stemName.substring(stemName.indexOf('-') + 1);
            ObjectNode holder = new Part(path, path.resolveSibling(n + ".json"), false).probe();
            if (holder == null) continue;
            String session = holder.path("session").asText("");
            if (session.isEmpty()) session = "?";
            if (!session.equals(sessionId) && !found.containsKey(session)) {
                ObjectNode o = Json.object();
                o.put("device", dev).put("session", session);
                found.put(session, o);
            }
        }
        if (since > 0) { // and those that started, and maybe ended, while this one ran
            for (ObjectNode o : overlapped(sessionId.isEmpty() ? session : sessionId, since)) found.putIfAbsent(o.get("session").asText(), o);
        }
        out.addAll(found.values());
        out.sort(java.util.Comparator.comparing((ObjectNode o) -> o.get("device").asText()).thenComparing(o -> o.get("session").asText()));
        return out;
    }

    static double now() { return System.currentTimeMillis() / 1000.0; }

    /** Epoch seconds to the millisecond, written as Python writes them (1796842151.884, not 1.796842151884E9). */
    static java.math.BigDecimal seconds(double s) { return java.math.BigDecimal.valueOf(Math.round(s * 1000)).movePointLeft(3); }

    /** Append to the overlap log (one short line: appends from several processes do not mix); when it has grown, keep only the
     *  last day's entries. */
    private void log(ObjectNode entry) {
        Path path = root.resolve(OVERLAP_LOG);
        try {
            if (Files.isRegularFile(path) && Files.size(path) > OVERLAP_MAX_BYTES) {
                List<String> keep = new ArrayList<>();
                for (String line : Files.readAllLines(path)) if (entryTime(line) >= now() - OVERLAP_KEEP_S) keep.add(line);
                Files.write(path, keep);
            }
            Files.writeString(path, Json.compact(entry) + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException ignored) {
            Log.swallowed(ignored);
            // the log only adds notes; a measurement never fails for it
        }
    }

    static double entryTime(String line) {
        try {
            JsonNode e = Json.parse(line);
            return e.has("end") ? e.get("end").asDouble() : e.path("start").asDouble(0);
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** Measurements on other devices whose time overlapped [since, now], from the overlap log. One without an end that no longer
     *  holds its lock ended without saying so (a crash): it counts only if it started after {@code since}. */
    private List<ObjectNode> overlapped(String sessionId, double since) {
        List<String> lines;
        try {
            lines = Files.readAllLines(root.resolve(OVERLAP_LOG));
        } catch (IOException e) {
            return List.of();
        }
        java.util.LinkedHashMap<String, double[]> runs = new java.util.LinkedHashMap<>(); // session -> {start, end} (NaN: none)
        java.util.Map<String, String> devices = new java.util.HashMap<>();
        for (String line : lines) {
            JsonNode e;
            try {
                e = Json.parse(line);
            } catch (RuntimeException ex) {
                continue;
            }
            String s = e.path("session").asText("");
            if (s.isEmpty() || s.equals(sessionId) || e.path("device").asText("").equals(device)) continue;
            double[] run = runs.computeIfAbsent(s, k -> new double[]{Double.NaN, Double.NaN});
            devices.put(s, e.path("device").asText("?"));
            if (e.has("start")) run[0] = e.get("start").asDouble();
            if (e.has("end")) run[1] = e.get("end").asDouble();
        }
        List<ObjectNode> out = new ArrayList<>();
        runs.forEach((s, run) -> {
            if (Double.isNaN(run[0])) return;
            if (Double.isNaN(run[1]) && !stillMeasuring(devices.get(s), s) && run[0] < since) return;
            if (run[0] <= now() && (Double.isNaN(run[1]) || run[1] >= since)) {
                ObjectNode o = Json.object();
                o.put("device", devices.get(s)).put("session", s);
                out.add(o);
            }
        });
        return out;
    }

    private boolean stillMeasuring(String dev, String sessionId) {
        Path path = withDevice(root.resolve(LOCK_FILE), dev);
        ObjectNode holder = new Part(path, path.resolveSibling(path.getFileName() + ".json"), false).probe();
        return holder != null && holder.path("session").asText("").equals(sessionId);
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
        if (!device.isEmpty()) {
            session = sessionId;
            since = now();
            ObjectNode e = Json.object();
            e.put("device", device).put("session", sessionId).put("start", seconds(since));
            log(e);
        }
        return true;
    }

    public void release() {
        if (since > 0 && !held.isEmpty()) {
            ObjectNode e = Json.object();
            e.put("device", device).put("session", session).put("end", seconds(now()));
            log(e);
        }
        session = "";
        since = 0;
        for (int i = held.size() - 1; i >= 0; i--) held.get(i).release();
        held.clear();
    }

    /**
     * Who is measuring now (an empty object when unknown), or null when nobody is. Only looks: it neither keeps the locks nor
     * writes who holds them, so it never makes a measurement wait or look busy.
     */
    public ObjectNode busy() {
        for (Part p : parts) {
            ObjectNode h = p.probe();
            if (h != null) return h.isEmpty() ? holder() : h;
        }
        return null;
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
