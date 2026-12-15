// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Projects: a saved application setup (how to launch it) plus its run history, created from what
 * Java developers have: a Maven or Gradle project, a runnable JAR, or a classes folder. Stored as
 * <projects>/<id>.json.
 */
public final class Projects {
    private final Path root;

    public Projects(Path root) {
        this.root = root;
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create the projects folder " + root + ": " + e.getMessage(), e);
        }
    }

    public Path root() { return root; }

    static ObjectNode project(String name, String source, String folder) {
        ObjectNode p = Json.object();
        p.put("id", "").put("name", name).put("source", source).put("folder", folder).put("created", "");
        p.putObject("config");
        p.putArray("main_classes");
        p.putArray("known_tasks");
        p.putArray("notes");
        return p;
    }

    // -- detection --------------------------------------------------------------------------------

    static final Pattern MAIN = Pattern.compile("public\\s+static\\s+void\\s+main\\s*\\(");
    static final Pattern PACKAGE = Pattern.compile("^\\s*package\\s+([\\w.]+)\\s*;", Pattern.MULTILINE);

    /** Fully qualified names of classes with a main method, found in Java sources. */
    static List<String> findMainClasses(List<Path> roots, int limit) {
        List<String> found = new ArrayList<>();
        for (Path r : roots) {
            if (!Files.isDirectory(r)) continue;
            try (Stream<Path> w = Files.walk(r)) {
                for (Path p : w.filter(x -> x.toString().endsWith(".java")).sorted().toList()) {
                    String text;
                    try {
                        text = Files.readString(p, StandardCharsets.UTF_8);
                    } catch (IOException e) {
                        continue;
                    }
                    if (!MAIN.matcher(text).find()) continue;
                    Matcher m = PACKAGE.matcher(text);
                    String stem = p.getFileName().toString().replaceFirst("\\.java$", "");
                    found.add(m.find() ? m.group(1) + "." + stem : stem);
                    if (found.size() >= limit) return found;
                }
            } catch (IOException ignored) {
                Log.swallowed(ignored);
                // unreadable folder
            }
        }
        return found;
    }

    static String jarMainClass(Path jar) {
        try (java.util.jar.JarFile j = new java.util.jar.JarFile(jar.toFile())) {
            java.util.jar.Manifest m = j.getManifest();
            String main = m == null ? null : m.getMainAttributes().getValue("Main-Class");
            return main == null ? "" : main.strip();
        } catch (IOException e) {
            return "";
        }
    }

    static List<String> tool(Path folder, String wrapper, String fallback) {
        Path script = folder.resolve(wrapper + (Command.IS_WINDOWS ? (wrapper.equals("mvnw") ? ".cmd" : ".bat") : ""));
        if (Files.isRegularFile(script)) return Command.IS_WINDOWS ? List.of("cmd", "/c", script.toString()) : List.of(script.toString());
        return Command.which(fallback).map(p -> List.of(p.toString())).orElse(List.of());
    }

    /** Runtime classpath of a Maven project: target/classes + dependencies (needs a prior build). */
    static String[] mavenClasspath(Path folder, List<String> notes) throws IOException {
        List<String> mvn = tool(folder, "mvnw", "mvn");
        String deps = "";
        if (!mvn.isEmpty()) {
            Path tmp = Files.createTempDirectory("tornado-perf-cp-");
            try {
                Path out = tmp.resolve("cp.txt");
                List<String> cmd = new ArrayList<>(mvn);
                cmd.addAll(List.of("-q", "dependency:build-classpath", "-Dmdep.includeScope=runtime", "-Dmdep.outputFile=" + out));
                Command.Result r = Command.run(cmd, Duration.ofMinutes(10), null, folder);
                if (r.ok() && Files.isRegularFile(out)) deps = Files.readString(out).strip();
                else notes.add("Could not get dependencies from Maven: " + tail(r.output(), 300));
            } finally {
                SessionStore.deleteTree(tmp);
            }
        } else {
            notes.add("Maven not found (no mvnw and no mvn on PATH): add dependency JARs manually.");
        }
        Path classes = folder.resolve("target/classes");
        if (!Files.isDirectory(classes)) notes.add("target/classes not found: build the project first (mvn package).");
        return new String[]{deps.isEmpty() ? classes.toString() : classes + java.io.File.pathSeparator + deps};
    }

    static final String GRADLE_INIT = """
            allprojects {
                tasks.register("tornadoPerfClasspath") {
                    doLast {
                        def ss = project.extensions.findByName("sourceSets")
                        if (ss != null && ss.findByName("main") != null) {
                            println("TORNADO_PERF_CP=" + ss.main.runtimeClasspath.asPath)
                        }
                    }
                }
            }
            """;

    static String gradleClasspath(Path folder, List<String> notes) throws IOException {
        List<String> gradle = tool(folder, "gradlew", "gradle");
        if (gradle.isEmpty()) {
            notes.add("Gradle not found (no gradlew and no gradle on PATH): set the classpath manually.");
            return "";
        }
        Path tmp = Files.createTempDirectory("tornado-perf-gradle-");
        try {
            Path init = tmp.resolve("tornado-perf.gradle");
            Files.writeString(init, GRADLE_INIT);
            List<String> cmd = new ArrayList<>(gradle);
            cmd.addAll(List.of("-q", "--init-script", init.toString(), "tornadoPerfClasspath"));
            Command.Result r = Command.run(cmd, Duration.ofMinutes(10), null, folder);
            List<String> paths = new ArrayList<>();
            for (String l : r.stdout().split("\\R")) if (l.startsWith("TORNADO_PERF_CP=")) paths.add(l.substring(16).strip());
            if (paths.isEmpty()) notes.add("Could not get the classpath from Gradle: " + tail(r.output(), 300));
            return String.join(java.io.File.pathSeparator, paths.stream().filter(p -> !p.isEmpty()).toList());
        } finally {
            SessionStore.deleteTree(tmp);
        }
    }

    static String tail(String s, int n) { s = s.strip(); return s.substring(Math.max(0, s.length() - n)); }

    /** A project (not saved yet) from a folder or JAR. */
    public static ObjectNode detect(Path path, boolean runBuildTool) throws IOException {
        path = path.toAbsolutePath().normalize();
        boolean file = Files.isRegularFile(path);
        String name = file ? path.getFileName().toString().replaceFirst("\\.[^.]*$", "") : path.getFileName().toString();
        ObjectNode p = project(name, "manual", (file ? path.getParent() : path).toString());
        RunConfig cfg = new RunConfig();
        cfg.name = name;
        cfg.workingDir = p.get("folder").asText();
        List<String> notes = new ArrayList<>(), mains = new ArrayList<>();
        if (file && path.toString().toLowerCase().endsWith(".jar")) {
            p.put("source", "jar");
            cfg.mode = "jar";
            cfg.jar = path.toString();
            String main = jarMainClass(path);
            if (!main.isEmpty()) mains.add(main);
            else {
                cfg.mode = "classpath";
                cfg.classpath = path.toString();
                notes.add("The JAR has no Main-Class; choose the main class.");
            }
        } else if (Files.isRegularFile(path.resolve("pom.xml"))) {
            p.put("source", "maven");
            cfg.classpath = runBuildTool ? mavenClasspath(path, notes)[0] : path.resolve("target/classes").toString();
            mains.addAll(findMainClasses(List.of(path.resolve("src/main/java")), 50));
        } else if (Files.isRegularFile(path.resolve("build.gradle")) || Files.isRegularFile(path.resolve("build.gradle.kts"))) {
            p.put("source", "gradle");
            cfg.classpath = runBuildTool ? gradleClasspath(path, notes) : "";
            if (cfg.classpath.isEmpty()) cfg.classpath = path.resolve("build/classes/java/main").toString();
            mains.addAll(findMainClasses(List.of(path.resolve("src/main/java")), 50));
        } else if (Files.isDirectory(path)) {
            p.put("source", "classes");
            Path lib = Files.isDirectory(path.resolve("lib")) ? path.resolve("lib") : path.getParent().resolve("lib");
            cfg.classpath = Files.isDirectory(lib) ? path + java.io.File.pathSeparator + lib + java.io.File.separator + "*" : path.toString();
            mains.addAll(findMainClasses(List.of(path), 50));  // sources next to classes, if any
        } else {
            throw new IllegalArgumentException(path + " is not a JAR or a folder");
        }
        if (!mains.isEmpty() && cfg.mode.equals("classpath")) cfg.mainClass = mains.get(0);
        p.set("config", cfg.toJson());
        p.set("main_classes", Json.toArray(mains));
        p.set("notes", Json.toArray(notes));
        return p;
    }

    // -- store ------------------------------------------------------------------------------------

    Path path(String id) { return root.resolve(Names.checkId(id, "project id") + ".json"); }

    public ObjectNode save(ObjectNode p) throws IOException {
        if (Json.text(p, "id").isEmpty()) {
            p.put("id", Names.slug(Json.text(p, "name"), "project", 30) + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 6));
            p.put("created", OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS).toString().replace("Z", "+00:00"));
        }
        ObjectNode cfg = p.path("config").isObject() ? (ObjectNode) p.get("config") : p.putObject("config");
        cfg.put("project", Json.text(p, "id"));
        Json.write(path(Json.text(p, "id")), p);
        return p;
    }

    public ObjectNode get(String id) throws IOException {
        JsonNode n = Json.read(path(id));
        if (!n.isObject()) throw new IOException("project " + id + " is not an object");
        return upgrade((ObjectNode) n);
    }

    public List<ObjectNode> list() {
        List<ObjectNode> out = new ArrayList<>();
        try (Stream<Path> files = Files.list(root)) {
            for (Path f : files.filter(x -> x.toString().endsWith(".json")).toList()) {
                try {
                    JsonNode n = Json.read(f);
                    if (n.isObject()) out.add(upgrade((ObjectNode) n));
                } catch (IOException | RuntimeException ignored) {
                    Log.swallowed(ignored);
                    // a broken project file
                }
            }
        } catch (IOException e) {
            return out;
        }
        out.sort(Comparator.comparing((ObjectNode p) -> Json.text(p, "created")).reversed());
        return out;
    }

    public void delete(String id) throws IOException { Files.deleteIfExists(path(id)); }

    /** Sessions of a project, newest first (runs of a comparison are under their parent). */
    public List<Session> history(String id, SessionStore sessions) {
        return sessions.list().stream().filter(s -> s.project().equals(id) && s.parent().isEmpty()).toList();
    }

    /** Remember the TornadoVM task names seen in a session's results. */
    public void learnTasks(String id, Session s) throws IOException {
        ObjectNode p = get(id);
        List<String> names = new ArrayList<>(Json.strings(p.get("known_tasks")));
        int before = names.size();
        for (JsonNode k : s.summaries().path("tornado-profiler").path("kernels")) {
            String n = Json.text(k, "name");
            if (!n.isEmpty() && !names.contains(n)) names.add(n);
        }
        for (JsonNode t : s.summaries().path("tornado-bytecodes").path("tasks")) {
            if (!t.asText().isEmpty() && !names.contains(t.asText())) names.add(t.asText());
        }
        if (names.size() != before) {
            p.set("known_tasks", Json.toArray(names));
            save(p);
        }
    }

    /**
     * Projects saved by older versions: the MatMul example used to be compiled once, when created,
     * with the Settings JDK and no --release (TornadoVM's older JDK could not load the classes). It
     * now runs MatMul.java itself, compiled for the Java that runs it.
     */
    static ObjectNode upgrade(ObjectNode p) {
        JsonNode cfg = p.path("config");
        String folder = Json.text(p, "folder");
        if (cfg.isObject() && !folder.isEmpty() && "MatMul".equals(Json.text(cfg, "main_class"))
                && List.of("", "classpath").contains(Json.text(cfg, "mode"))
                && Path.of(folder, "classes").toString().equals(Path.of(Json.text(cfg, "classpath").isEmpty() ? "-" : Json.text(cfg, "classpath")).toString())
                && Files.isRegularFile(Path.of(folder, "MatMul.java"))) {
            ((ObjectNode) cfg).put("mode", "file").put("java_file", Path.of(folder, "MatMul.java").toString()).put("classpath", "").put("main_class", "");
        }
        return p;
    }

    /** The latest earlier completed run of the same project on the same target. */
    public static Session previousRun(SessionStore sessions, Session s) {
        if (s.project().isEmpty() || !List.of("run", "trace").contains(s.kind())) return null;
        for (Session x : sessions.list()) {
            if (!x.id().equals(s.id()) && x.project().equals(s.project()) && x.kind().equals(s.kind())
                    && x.status().equals(Session.COMPLETED) && x.created().compareTo(s.created()) <= 0
                    && Json.text(x.target(), "key").equals(Json.text(s.target(), "key"))) {
                return x;
            }
        }
        return null;
    }

    public static ArrayNode historyJson(List<Session> history) {
        ArrayNode out = Json.array();
        for (Session s : history) {
            ObjectNode r = out.addObject();
            r.put("id", s.id()).put("name", s.name()).put("kind", s.kind()).put("status", s.status()).put("created", s.created())
                    .put("target", Json.text(s.target(), "label"));
            Double w = s.wallTime(), cv = s.wallTimeCv();
            if (w == null) r.putNull("wall_time_s"); else r.put("wall_time_s", w);
            if (cv == null) r.putNull("wall_time_cv"); else r.put("wall_time_cv", cv);
        }
        return out;
    }
}
