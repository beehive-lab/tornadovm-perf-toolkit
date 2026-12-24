// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import uk.ac.manchester.tornado.perf.viz.TornadoViz;

/**
 * Sessions on disk: one folder per session with a session.json (the same layout as the Python
 * edition). Session files can come from others (zips, GPU servers), so ids must be plain names
 * inside the store and artifact paths must stay inside their session's folder.
 */
public final class SessionStore {
    public static final int MAX_ZIP_FILES = 20_000;
    public static final long MAX_ZIP_BYTES = 8L << 30;
    public static final String REDACTED = "<redacted>";
    public static final List<String> JFR_PRIVATE_EVENTS = List.of("jdk.InitialEnvironmentVariable", "jdk.InitialSystemProperty");

    /** Summarizes the artifacts of one tool (tool id, session folder, artifacts) -> summary. */
    public static final Map<String, BiFunction<Path, List<JsonNode>, JsonNode>> SUMMARIZERS = new java.util.concurrent.ConcurrentHashMap<>();

    private final Path root;

    public SessionStore(Path root) {
        this.root = root;
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create the sessions folder " + root + ": " + e.getMessage(), e);
        }
    }

    public Path root() { return root; }

    /** The folder of a session; only plain names directly inside the store. */
    public Path path(String sessionId) {
        Names.checkId(sessionId, "session id");
        Path folder = root.resolve(sessionId);
        try {
            if (!folder.toAbsolutePath().normalize().getParent().equals(root.toAbsolutePath().normalize())) {
                throw new IllegalArgumentException("invalid session id: '" + sessionId + "'");
            }
        } catch (NullPointerException e) {
            throw new IllegalArgumentException("invalid session id: '" + sessionId + "'");
        }
        return folder;
    }

    /** A file of a session; {@code rel} comes from session.json and must stay inside the folder. */
    public Path artifactPath(String sessionId, String rel) {
        Path folder = path(sessionId).toAbsolutePath().normalize();
        Path target = folder.resolve(rel).normalize();
        if (!safeRelative(rel) || !target.startsWith(folder)) {
            throw new IllegalArgumentException("'" + rel + "' is outside the session folder");
        }
        return target;
    }

    public List<String> validIds(List<String> ids) {
        List<String> out = new ArrayList<>();
        for (String id : ids) {
            try {
                path(id);
                out.add(id);
            } catch (IllegalArgumentException ignored) {
                Log.swallowed(ignored);
                // a crafted or broken id
            }
        }
        return out;
    }

    /** A path inside a session folder: relative, without '..', a drive or a root. */
    public static boolean safeRelative(String rel) {
        if (rel == null || rel.isEmpty() || rel.indexOf('\0') >= 0) return false;
        String norm = rel.replace('\\', '/');
        if (norm.startsWith("/") || norm.matches("^[A-Za-z]:.*")) return false;
        for (String part : norm.split("/")) if (part.equals("..")) return false;
        return true;
    }

    private static Session checked(Session s) {
        ArrayNode kept = Json.array();
        for (JsonNode a : s.artifacts()) if (a.isObject() && safeRelative(Json.text(a, "path"))) kept.add(a);
        s.json().set("artifacts", kept);
        ArrayNode passes = Json.array();
        for (JsonNode p : s.passes()) {
            if (p.isObject() && (Json.text(p, "dir").isEmpty() || safeRelative(Json.text(p, "dir")))) passes.add(p);
        }
        s.json().set("passes", passes);
        return s;
    }

    public Session create(String name, String kind, String status) throws IOException {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        String id = now.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + "-" + Names.slug(name, "session", 40) + "-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 4);
        ObjectNode data = Json.object();
        data.put("id", id).put("name", name).put("kind", kind)
                .put("created", now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSSxxx"))).put("status", status);
        Session s = new Session(data);
        Files.createDirectories(path(id));
        save(s);
        return s;
    }

    public void save(Session s) throws IOException { Json.write(path(s.id()).resolve("session.json"), s.json()); }

    public Session get(String sessionId) throws IOException {
        JsonNode data = Json.read(path(sessionId).resolve("session.json"));
        if (!data.isObject()) throw new IOException("session.json of " + sessionId + " is not an object");
        return checked(new Session((ObjectNode) data));
    }

    /** All readable sessions, newest first. */
    public List<Session> list() {
        List<Session> out = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(root)) {
            for (Path dir : dirs.toList()) {
                Path meta = dir.resolve("session.json");
                if (!Files.isRegularFile(meta)) continue;
                try {
                    JsonNode data = Json.read(meta);
                    if (data.isObject() && !Json.text(data, "id").isEmpty()) out.add(checked(new Session((ObjectNode) data)));
                } catch (IOException | RuntimeException ignored) {
                    Log.swallowed(ignored);
                    // a broken session.json must not break the list
                }
            }
        } catch (IOException e) {
            return out;
        }
        out.sort(Comparator.comparing(Session::created).reversed());
        return out;
    }

    public void delete(String sessionId) throws IOException {
        Path folder = path(sessionId);
        if (Files.isSymbolicLink(folder)) {
            Files.delete(folder);
            return;
        }
        deleteTree(folder);
    }

    public static void deleteTree(Path folder) throws IOException {
        if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(folder, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    public static long size(Path folder) {
        try (Stream<Path> files = Files.walk(folder)) {
            return files.filter(Files::isRegularFile).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (IOException e) {
                    return 0;
                }
            }).sum();
        } catch (IOException e) {
            return 0;
        }
    }

    // -- sharing -------------------------------------------------------------------------------------

    /** session.json for sharing: the values of environment variables set for the run are hidden. */
    static ObjectNode redacted(ObjectNode data) {
        ObjectNode copy = data.deepCopy();
        JsonNode env = copy.path("config").path("env");
        if (env.isObject()) {
            ObjectNode hidden = Json.object();
            env.fieldNames().forEachRemaining(k -> hidden.put(k, REDACTED));
            ((ObjectNode) copy.get("config")).set("env", hidden);
        }
        return copy;
    }

    /**
     * Zip a session to share it; environment values are hidden, and JFR recordings lose the events
     * that copy the process environment (with the JDK's `jfr scrub`, JDK 19+; otherwise a note says so).
     */
    public Path exportZip(String sessionId, Path dest, String jfrTool, List<String> notes) throws IOException {
        Path src = path(sessionId);
        List<String> raw = new ArrayList<>();
        Path tmp = Files.createTempDirectory("tornado-perf-export-");
        try (OutputStream out = Files.newOutputStream(dest); ZipOutputStream zip = new ZipOutputStream(out);
             Stream<Path> walk = Files.walk(src)) {
            for (Path file : walk.sorted().toList()) {
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                String arc = sessionId + "/" + src.relativize(file).toString().replace('\\', '/');
                zip.putNextEntry(new ZipEntry(arc));
                if (file.getFileName().toString().equals("session.json") && file.getParent().equals(src)) {
                    zip.write(Json.pretty(redacted((ObjectNode) Json.read(file))).getBytes(StandardCharsets.UTF_8));
                } else if (file.getFileName().toString().toLowerCase().endsWith(".jfr")) {
                    Path clean = tmp.resolve(raw.size() + "-" + file.getFileName());
                    boolean ok = false;
                    if (jfrTool != null && !jfrTool.isEmpty()) {
                        ok = Command.run(List.of(jfrTool, "scrub", "--exclude-events", String.join(",", JFR_PRIVATE_EVENTS),
                                file.toString(), clean.toString()), java.time.Duration.ofMinutes(10), null, null).ok();
                    }
                    if (ok && Files.isRegularFile(clean)) Files.copy(clean, zip);
                    else {
                        Files.copy(file, zip);
                        raw.add(file.getFileName().toString());
                    }
                } else {
                    Files.copy(file, zip);
                }
                zip.closeEntry();
            }
        } finally {
            deleteTree(tmp);
        }
        if (!raw.isEmpty() && notes != null) {
            notes.add(raw.size() + " JFR recording(s) are included as recorded: they contain the application's environment "
                    + "variables and system properties (scrubbing them needs the jfr tool of JDK 19+).");
        }
        return dest;
    }

    /** Add a session exported with exportZip: unpacked to a temporary folder and checked first. */
    public Session importZip(Path archive, boolean existOk) throws IOException {
        try (ZipFile zf = new ZipFile(archive.toFile())) {
            List<? extends ZipEntry> entries = java.util.Collections.list(zf.entries());
            Set<String> top = new HashSet<>();
            long total = 0;
            for (ZipEntry e : entries) {
                String n = e.getName();
                top.add(n.split("/", 2)[0]);
                if (n.startsWith("/") || n.startsWith("\\") || n.contains(":") || n.contains("\0")
                        || List.of(n.replace('\\', '/').split("/")).contains("..")) {
                    throw new IllegalArgumentException("Not a session archive");
                }
                total += Math.max(0, e.getSize());
            }
            if (top.size() != 1) throw new IllegalArgumentException("Not a session archive");
            if (entries.size() > MAX_ZIP_FILES || total > MAX_ZIP_BYTES) {
                throw new IllegalArgumentException("The archive is too large (over " + MAX_ZIP_FILES + " files or "
                        + (MAX_ZIP_BYTES >> 30) + " GB unpacked).");
            }
            String id = top.iterator().next();
            Path target = path(id);
            if (Files.exists(target)) {
                if (existOk) return get(id);
                throw new IllegalArgumentException("Session " + id + " already exists");
            }
            Path tmp = Files.createTempDirectory(root, ".import-");
            try {
                long written = 0;
                for (ZipEntry e : entries) {
                    Path out = tmp.resolve(e.getName()).normalize();
                    if (!out.startsWith(tmp)) throw new IllegalArgumentException("Not a session archive");
                    if (e.isDirectory()) {
                        Files.createDirectories(out);
                        continue;
                    }
                    Files.createDirectories(out.getParent());
                    try (InputStream in = zf.getInputStream(e)) {
                        written += Files.copy(in, out);
                    }
                    if (written > MAX_ZIP_BYTES) throw new IllegalArgumentException("The archive is too large.");
                }
                Path meta = tmp.resolve(id).resolve("session.json");
                JsonNode data;
                try {
                    data = Json.read(meta);
                } catch (IOException | RuntimeException ex) {
                    throw new IllegalArgumentException("Not a session archive (no readable session.json)");
                }
                if (!data.isObject() || !id.equals(Json.text(data, "id"))) {
                    throw new IllegalArgumentException("Not a session archive (session.json names another session)");
                }
                if (Json.text(data, "origin").isEmpty()) ((ObjectNode) data).put("origin", "zip:" + archive.getFileName());
                Json.write(meta, data);
                Files.move(tmp.resolve(id), target, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                deleteTree(tmp);
            }
            return get(id);
        }
    }

    // -- imports -------------------------------------------------------------------------------------

    /** Which tool produced a file (by name and content). */
    public static String detectTool(Path path) {
        String name = path.getFileName().toString().toLowerCase();
        if (name.endsWith(".nsys-rep") || name.endsWith(".qdrep")) return "nsight-systems";
        if (name.endsWith(".jfr")) return "jfr";
        if (name.endsWith(".rgp")) return "rgp";
        if (name.endsWith(".collapsed")) return "async-profiler";
        if (Files.isDirectory(path)) {
            if (Files.exists(path.resolve("config"))) return "vtune";
            try (Stream<Path> s = Files.list(path)) {
                return s.anyMatch(p -> p.toString().endsWith(".vtune")) ? "vtune" : "";
            } catch (IOException e) {
                return "";
            }
        }
        String head;
        try (InputStream in = Files.newInputStream(path)) {
            head = new String(in.readNBytes(200_000), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
        if (name.endsWith(".json") && head.contains("\"primaryMetric\"") && head.contains("\"benchmark\"")) return "jmh";
        if (head.contains("Interpreter instance running bytecodes")) return "tornado-bytecodes";
        if (head.contains("TOTAL_TASK_GRAPH_TIME") || head.stripLeading().startsWith("Task Graph,")) return "tornado-profiler";
        return "";
    }

    static final Map<String, String> KIND = Map.of("tornado-profiler", "profile", "tornado-bytecodes", "bytecodes",
            "jfr", "jfr", "async-profiler", "flamegraph");

    /** Add an existing profiler output to a (new) session and summarize it. */
    public Session importFile(Path src, String tool, String sessionId) throws IOException {
        String t = tool == null || tool.isEmpty() ? detectTool(src) : tool;
        if ((t.isEmpty() || t.equals("tornado-bytecodes")) && Files.isRegularFile(src)) {
            try (InputStream in = Files.newInputStream(src)) {
                String head = new String(in.readNBytes(200_000), StandardCharsets.UTF_8);
                if (TornadoViz.isTable(head)) throw new IllegalArgumentException(TornadoViz.TABLE_HINT);
            }
        }
        if (t.isEmpty()) throw new IllegalArgumentException("Cannot tell which tool produced " + src.getFileName() + "; choose it explicitly.");
        String stem = src.getFileName().toString().replaceFirst("\\.[^.]*$", "");
        Session s = sessionId == null || sessionId.isEmpty() ? create(stem, "import", Session.IMPORTED) : get(sessionId);
        Path destDir = path(s.id()).resolve("imported");
        Files.createDirectories(destDir);
        Path dest = destDir.resolve(src.getFileName().toString());
        if (Files.isDirectory(src)) copyTree(src, dest);
        else Files.copy(src, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
        s.addArtifact(t, KIND.getOrDefault(t, "report"), "imported/" + src.getFileName(), "Imported " + src.getFileName());
        s.addTool(t);
        return resummarize(s);
    }

    public Session resummarize(Session s) throws IOException {
        Path base = path(s.id());
        for (String tool : s.tools()) {
            BiFunction<Path, List<JsonNode>, JsonNode> f = SUMMARIZERS.get(tool);
            if (f == null) continue;  // summaries of tools not ported yet are kept as they are
            List<JsonNode> arts = new ArrayList<>();
            s.artifacts().forEach(a -> { if (Json.text(a, "tool").equals(tool)) arts.add(a); });
            try {
                s.summaries().set(tool, f.apply(base, arts));
            } catch (RuntimeException e) {  // a broken file must not break the session list
                ObjectNode n = Json.object();
                n.putArray("notes").add("Could not summarize: " + e.getMessage());
                s.summaries().set(tool, n);
            }
        }
        save(s);
        return s;
    }

    private static void copyTree(Path src, Path dest) throws IOException {
        try (Stream<Path> walk = Files.walk(src)) {
            for (Path p : walk.toList()) {
                Path out = dest.resolve(src.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(out);
                else Files.copy(p, out, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    @SuppressWarnings("unused")
    private static <T> List<T> list(Enumeration<T> e) { return java.util.Collections.list(e); }
}
