// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.toml.TomlMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemAlreadyExistsException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * App recipes: how to profile a specific TornadoVM application (jitLLM, ...).
 *
 * <p>A recipe says how the app starts, how it switches TornadoVM's profiler and bytecode log on, where it writes its
 * own metrics and how to name the steps of its run. Recording an app is a trace of that command. Recipes are TOML
 * files: the shipped ones and the user's own in {@code <data folder>/recipes}
 * (a file with the same id replaces the shipped one).
 */
public final class Apps {
    static final String SHIPPED = "/tornado-perf/recipes";
    static final Set<String> KEEP_FROM_SHELL = Set.of("TORNADOVM_HOME", "JAVA_HOME", "TORNADO_SDK");

    private Apps() {}

    /** A recipe with every field present, as the Python dataclasses. */
    public record Recipe(ObjectNode data) {
        public String id() { return data.path("id").asText(); }
        public String name() { return data.path("name").asText(); }
        public String metrics() { return data.path("metrics").asText(""); }
        public ArrayNode settings() { return (ArrayNode) data.get("settings"); }
        public ObjectNode depths() { return (ObjectNode) data.get("depths"); }
        public ArrayNode steps() { return (ArrayNode) data.get("steps"); }
        public ObjectNode stepsDefault() { return (ObjectNode) data.get("steps_default"); }

        public ObjectNode toJson(Map<String, String> values) {
            ObjectNode o = Json.object();
            for (String f : List.of("id", "name", "description", "repository")) o.set(f, data.get(f));
            o.set("settings", settings().deepCopy());
            ArrayNode depths = o.putArray("depths");
            depths().forEach(d -> depths.add(d.deepCopy()));
            o.set("source", data.get("source"));
            if (values != null) o.set("values", Json.MAPPER.valueToTree(values));
            return o;
        }
    }

    static Recipe parse(String toml, String source) throws IOException {
        JsonNode raw = new TomlMapper().readTree(toml);
        ObjectNode d = Json.object();
        for (String f : List.of("id", "name", "description", "repository", "working_dir", "metrics")) d.put(f, raw.path(f).asText(""));
        d.set("command", strings(raw.get("command")));
        d.set("env", textMap(raw.get("env")));
        d.set("jvm_options", strings(raw.get("jvm_options")));
        ArrayNode settings = d.putArray("settings");
        for (JsonNode s : raw.path("settings")) {
            ObjectNode o = settings.addObject();
            o.put("id", s.path("id").asText()).put("label", s.path("label").asText()).put("kind", s.path("kind").asText("text"))
                    .put("default", s.has("default") ? s.get("default").asText() : "").put("help", s.path("help").asText(""));
            o.set("candidates", strings(s.get("candidates")));
            o.put("contains", s.path("contains").asText(""));
            o.set("glob", strings(s.get("glob")));
            o.put("pick", s.path("pick").asText("first"));
        }
        ObjectNode depths = d.putObject("depths");
        raw.path("depths").fields().forEachRemaining(e -> {
            JsonNode v = e.getValue();
            ObjectNode o = depths.putObject(e.getKey());
            o.put("id", e.getKey()).put("name", v.path("name").asText()).put("description", v.path("description").asText(""));
            o.set("sources", strings(v.get("sources")));
            o.set("app_managed", strings(v.get("app_managed")));
            o.set("args", strings(v.get("args")));
            o.set("set", textMap(v.get("set")));
        });
        d.set("steps", raw.path("steps").isArray() ? raw.get("steps").deepCopy() : Json.array());
        d.set("steps_default", raw.path("steps_default").isObject() ? raw.get("steps_default").deepCopy() : Json.object());
        d.put("source", source);
        return new Recipe(d);
    }

    private static ArrayNode strings(JsonNode n) {
        ArrayNode a = Json.array();
        if (n != null && n.isArray()) n.forEach(x -> a.add(x.asText()));
        return a;
    }

    private static ObjectNode textMap(JsonNode n) {
        ObjectNode o = Json.object();
        if (n != null && n.isObject()) n.fields().forEachRemaining(e -> o.put(e.getKey(), e.getValue().asText()));
        return o;
    }

    public static Path userDir(Path sessionsRoot) {
        return sessionsRoot.getParent().resolve("recipes");
    }

    /** The shipped recipes (from the jar or the classes folder) and the user's own, by id. */
    public static Map<String, Recipe> loadRecipes(Path sessionsRoot) throws IOException {
        Map<String, Recipe> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : shipped().entrySet()) {
            Recipe r = parse(e.getValue(), e.getKey());
            out.put(r.id(), r);
        }
        if (sessionsRoot != null && sessionsRoot.getParent() != null && Files.isDirectory(userDir(sessionsRoot))) {
            try (Stream<Path> files = Files.list(userDir(sessionsRoot))) {
                for (Path p : files.filter(p -> p.getFileName().toString().endsWith(".toml")).sorted().toList()) {
                    Recipe r = parse(Files.readString(p), p.toString());
                    out.put(r.id(), r);  // the user's file replaces the shipped one
                }
            }
        }
        return out;
    }

    private static volatile Map<String, String> shipped;

    /** source name -> TOML text of the shipped recipes, sorted by file name. */
    static Map<String, String> shipped() {
        if (shipped != null) return shipped;
        Map<String, String> out = new TreeMap<>();
        URL url = Apps.class.getResource(SHIPPED);
        if (url != null) {
            try {
                URI uri = url.toURI();
                if (uri.getScheme().equals("jar")) {
                    FileSystem fs;
                    try {
                        fs = FileSystems.newFileSystem(uri, Map.of());
                    } catch (FileSystemAlreadyExistsException e) {
                        fs = FileSystems.getFileSystem(uri);
                    }
                    readAll(fs.getPath(SHIPPED), out);
                } else {
                    readAll(Path.of(uri), out);
                }
            } catch (IOException | URISyntaxException e) {
                throw new IllegalStateException("Cannot read the shipped app recipes: " + e.getMessage(), e);
            }
        }
        shipped = out;
        return out;
    }

    private static void readAll(Path dir, Map<String, String> out) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            for (Path p : files.filter(p -> p.getFileName().toString().endsWith(".toml")).toList()) {
                try (InputStream in = Files.newInputStream(p)) {
                    out.put(p.getFileName().toString(), new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                }
            }
        }
    }

    // -- settings ---------------------------------------------------------------------------------------------------

    static Path expand(String path) {
        return Path.of(expandText(path));
    }

    /** {@link #expand} as text: a glob pattern is not a valid Windows path ('*' is reserved there). */
    static String expandText(String path) {
        if (path.equals("~") || path.startsWith("~/") || path.startsWith("~\\")) return System.getProperty("user.home") + path.substring(1);
        return path;
    }

    /** Files a "file" setting can choose from (e.g. the models in ~/models), smallest first. */
    public static List<String> choices(JsonNode setting) {
        Set<Path> found = new LinkedHashSet<>();
        for (JsonNode pattern : setting.path("glob")) found.addAll(glob(pattern.asText()));
        List<Path> files = new ArrayList<>();
        for (Path p : found) {
            try {
                if (Files.isRegularFile(p)) files.add(p.toRealPath());
            } catch (IOException ignored) {
                Log.swallowed(ignored);
                // vanished or unreadable
            }
        }
        List<Path> unique = new ArrayList<>(new LinkedHashSet<>(files));
        unique.sort(Comparator.comparingLong(Apps::size).thenComparing(Path::toString));
        return unique.stream().map(Path::toString).toList();
    }

    private static long size(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0;
        }
    }

    /** glob.glob(os.path.expanduser(pattern)): wildcards in any segment; '*' does not match names starting with a dot. */
    static List<Path> glob(String pattern) {
        String expanded = expandText(pattern);
        // Windows takes either separator, also mixed (C:\Users\me/models/*.gguf); elsewhere a backslash is part of a name
        String[] parts = expanded.split(Command.IS_WINDOWS ? "[/\\\\]" : "/", -1);
        int first = 0;
        while (first < parts.length && !hasMagic(parts[first])) first++;
        if (first == parts.length) {
            Path p = Path.of(expanded);
            return Files.exists(p) ? List.of(p) : List.of();
        }
        String base = String.join("/", java.util.Arrays.copyOfRange(parts, 0, first));
        List<Path> current = new ArrayList<>(List.of(base.isEmpty() ? Path.of(expanded.startsWith("/") ? "/" : ".") : Path.of(base)));
        for (int i = first; i < parts.length; i++) {
            String part = parts[i];
            List<Path> next = new ArrayList<>();
            for (Path dir : current) {
                if (!hasMagic(part)) {
                    Path p = dir.resolve(part);
                    if (Files.exists(p)) next.add(p);
                    continue;
                }
                if (!Files.isDirectory(dir)) continue;
                PathMatcher m = FileSystems.getDefault().getPathMatcher("glob:" + part);
                try (Stream<Path> s = Files.list(dir)) {
                    s.filter(p -> {
                        String n = p.getFileName().toString();
                        return (!n.startsWith(".") || part.startsWith(".")) && m.matches(p.getFileName());
                    }).sorted().forEach(next::add);
                } catch (IOException ignored) {
                    Log.swallowed(ignored);
                    // unreadable folder
                }
            }
            current = next;
        }
        return current;
    }

    private static boolean hasMagic(String s) {
        return s.contains("*") || s.contains("?") || s.contains("[");
    }

    public static String defaultValue(JsonNode setting) {
        String kind = setting.path("kind").asText();
        if (kind.equals("folder")) {
            String contains = setting.path("contains").asText("");
            for (JsonNode c : setting.path("candidates")) {
                Path p = expand(c.asText());
                if (Files.isDirectory(p) && (contains.isEmpty() || Files.exists(p.resolve(contains)))) return p.toString();
            }
            return "";
        }
        if (kind.equals("file") && !setting.path("glob").isEmpty()) {
            List<String> options = choices(setting);
            if (options.isEmpty()) return "";
            return setting.path("pick").asText().equals("largest") ? options.get(options.size() - 1) : options.get(0);
        }
        return setting.path("default").asText("");
    }

    /** Setting values: the given ones, else the recipe's defaults (found folders and files). */
    public static Map<String, String> resolve(Recipe recipe, JsonNode values) {
        Map<String, String> out = new LinkedHashMap<>();
        for (JsonNode s : recipe.settings()) {
            String id = s.path("id").asText();
            JsonNode v = values == null ? null : values.get(id);
            boolean given = v != null && !v.isNull() && !(v.isTextual() && v.asText().isEmpty()) && !(v.isNumber() && v.asDouble() == 0)
                    && !(v.isBoolean() && !v.asBoolean());
            out.put(id, given ? v.asText() : defaultValue(s));
        }
        return out;
    }

    /** Problems that stop the app from starting, in words for the user. */
    public static List<String> check(Recipe recipe, Map<String, String> values) {
        List<String> problems = new ArrayList<>();
        for (JsonNode s : recipe.settings()) {
            String kind = s.path("kind").asText(), label = s.path("label").asText(), contains = s.path("contains").asText("");
            String value = values.getOrDefault(s.path("id").asText(), "");
            if ((kind.equals("folder") || kind.equals("file")) && value.isEmpty()) {
                List<String> where = new ArrayList<>();
                (s.path("candidates").isEmpty() ? s.path("glob") : s.path("candidates")).forEach(x -> where.add(x.asText()));
                problems.add(label + ": not found" + (where.isEmpty() ? "" : " (looked in " + String.join(", ", where) + ")") + "; choose it.");
            } else if (kind.equals("folder") && !Files.isDirectory(Path.of(value))) {
                problems.add(label + ": " + value + " is not a folder.");
            } else if (kind.equals("folder") && !contains.isEmpty() && !Files.exists(Path.of(value).resolve(contains))) {
                problems.add(label + ": " + value + " has no " + contains + ".");
            } else if (kind.equals("file") && !Files.isRegularFile(Path.of(value))) {
                problems.add(label + ": " + value + " does not exist.");
            } else if (kind.equals("int") && !(value.length() > 0 && value.chars().allMatch(Character::isDigit))) {
                problems.add(label + ": " + PyFormat.repr(value) + " is not a whole number.");
            }
        }
        return problems;
    }

    // -- the trace to run -------------------------------------------------------------------------------------------

    static String fill(String template, Map<String, String> values) {
        String out = template;
        for (Map.Entry<String, String> e : values.entrySet()) out = out.replace("{" + e.getKey() + "}", e.getValue());
        return out;
    }

    /** The trace that records the app at this depth. {out} stays a placeholder: the trace replaces it with its output folder. */
    public static ObjectNode traceConfig(Recipe recipe, String depthId, JsonNode values, Environment env, String name, Map<String, String> shellEnv) {
        if (!recipe.depths().has(depthId)) {
            List<String> ids = new ArrayList<>();
            recipe.depths().fieldNames().forEachRemaining(ids::add);
            throw new IllegalArgumentException(recipe.name() + " has no depth " + PyFormat.repr(depthId) + "; choose one of " + String.join(", ", ids));
        }
        JsonNode depth = recipe.depths().get(depthId);
        Map<String, String> resolved = resolve(recipe, values);
        depth.path("set").fields().forEachRemaining(e -> resolved.put(e.getKey(), e.getValue().asText()));
        List<String> problems = check(recipe, resolved);
        if (!problems.isEmpty()) throw new IllegalArgumentException(String.join(" ", problems));
        Map<String, String> subst = new LinkedHashMap<>(resolved);
        String sdk = env.tornado != null ? env.tornado.sdk : "";
        String home = env.jdk != null && env.jdk.home() != null ? env.jdk.home() : "";
        subst.put("tornado_sdk", sdk == null || sdk.isEmpty() ? shellEnv.getOrDefault("TORNADOVM_HOME", "") : sdk);
        subst.put("java_home", home.isEmpty() ? shellEnv.getOrDefault("JAVA_HOME", "") : home);
        List<String> argv = new ArrayList<>();
        recipe.data().path("command").forEach(a -> argv.add(fill(a.asText(), subst)));
        depth.path("args").forEach(a -> argv.add(fill(a.asText(), subst)));
        // The user's own TORNADOVM_HOME / JAVA_HOME (from their shell) win over what the toolkit detected.
        ObjectNode procEnv = Json.object();
        recipe.data().path("env").fields().forEachRemaining(e -> {
            String k = e.getKey();
            if (KEEP_FROM_SHELL.contains(k) && !shellEnv.getOrDefault(k, "").isEmpty()) return;
            String v = fill(e.getValue().asText(), subst);
            if (!v.isEmpty()) procEnv.put(k, v);
        });
        ObjectNode cfg = Json.object();
        cfg.put("name", name == null || name.isEmpty() ? recipe.name() : name);
        cfg.put("command", Shell.join(argv));
        cfg.set("argv", Json.toArray(argv));
        cfg.put("working_dir", fill(recipe.data().path("working_dir").asText(""), subst));
        cfg.set("env", procEnv);
        cfg.set("sources", depth.path("sources").deepCopy());
        cfg.set("app_managed", depth.path("app_managed").deepCopy());
        ArrayNode jvm = cfg.putArray("extra_jvm_options");
        recipe.data().path("jvm_options").forEach(o -> jvm.add(fill(o.asText(), subst)));
        cfg.put("app", recipe.id()).put("app_depth", depthId);
        cfg.set("app_values", Json.MAPPER.valueToTree(resolved));
        cfg.put("project", "app:" + recipe.id()).put("stop", "exit");
        return cfg;
    }
}
