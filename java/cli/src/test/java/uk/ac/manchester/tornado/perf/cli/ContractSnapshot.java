// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import uk.ac.manchester.tornado.perf.core.Golden;
import uk.ac.manchester.tornado.perf.core.Json;
import uk.ac.manchester.tornado.perf.core.PyJson;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Contract 1, frozen: every JSON path each command's --json document had when it was recorded, with its type, in
 * {@code src/test/resources/contract/v1-paths.json}. A path that disappears, or whose type changes, fails the test,
 * whatever docs/CLI_CONTRACT.md says: removing a field is a breaking change, also when its row goes with it. New
 * paths are allowed (the contract lets fields be added); {@code -Dtornado.perf.updateFixtures=true} records them.
 * The update only adds: a path can leave the file only by editing it by hand, in a change that raises the contract
 * number.
 *
 * <p>Paths: {@code a.b} for object fields, {@code a[]} for the elements of an array. The walk stops at maps whose
 * keys are data rather than field names (tool ids, evidence names, summaries per tool, environment details that
 * differ per machine); those are recorded as {@code object} only.
 */
final class ContractSnapshot {
    private ContractSnapshot() {}

    static final Path FILE = Path.of(System.getProperty("user.dir")).resolve("src/test/resources/contract/v1-paths.json");

    /** Objects whose keys are data (ids, names), not contract fields. */
    static final Set<String> DATA_KEYED = Set.of("evidence", "summaries", "tools", "hardware", "jdk", "tornado", "metrics",
            "settings", "config", "target", "options", "tool_options", "values", "choices", "depths", "inputSchema",
            "properties", "data", "machine", "counts", "manual", "tool_names", "gpu_throttled_s", "try_it", "next", "remote");

    static List<String> check(Map<String, JsonNode> docs) {
        Map<String, Map<String, String>> recorded = load();
        List<String> problems = new ArrayList<>();
        Map<String, Map<String, String>> union = new TreeMap<>();
        recorded.forEach((k, v) -> union.put(k, new TreeMap<>(v)));
        docs.forEach((command, doc) -> {
            Map<String, String> now = paths(doc);
            Map<String, String> want = recorded.getOrDefault(command, Map.of());
            want.forEach((path, type) -> {
                String got = now.get(path);
                if (got == null) problems.add(command + ": contract 1 path " + path + " is gone");
                else if (!compatible(type, got)) problems.add(command + ": contract 1 path " + path + " was " + type + ", is " + got);
            });
            Map<String, String> u = union.computeIfAbsent(command, c -> new TreeMap<>());
            now.forEach((path, type) -> u.merge(path, type, (old, t) -> old.equals("null") ? t : old));
        });
        if (Golden.updating()) save(union);
        return problems;
    }

    static boolean compatible(String recorded, String now) {
        return recorded.equals(now) || recorded.equals("null") || now.equals("null");
    }

    static Map<String, String> paths(JsonNode doc) {
        Map<String, String> out = new TreeMap<>();
        walk(doc, "", out);
        return out;
    }

    private static void walk(JsonNode n, String path, Map<String, String> out) {
        if (!path.isEmpty()) out.merge(path, type(n), (a, b) -> a.equals("null") ? b : a);
        String last = path.substring(path.lastIndexOf('.') + 1);  // "tools[]" (an element) is not the map "tools"
        // a session's environment (machine details, load, lock) differs per machine: SESSION_FORMAT.md, not this contract
        boolean machine = last.equals("environment") && path.contains(".");
        if (n.isObject() && !DATA_KEYED.contains(last) && !machine) {
            for (Iterator<Map.Entry<String, JsonNode>> it = n.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                walk(e.getValue(), path.isEmpty() ? e.getKey() : path + "." + e.getKey(), out);
            }
        } else if (n.isArray()) {
            for (JsonNode e : n) walk(e, path + "[]", out);
        }
    }

    static String type(JsonNode n) {
        if (n == null || n.isNull()) return "null";
        if (n.isObject()) return "object";
        if (n.isArray()) return "array";
        if (n.isTextual()) return "string";
        if (n.isBoolean()) return "boolean";
        return "number";
    }

    static Map<String, Map<String, String>> load() {
        Map<String, Map<String, String>> out = new TreeMap<>();
        if (!Files.isRegularFile(FILE)) return out;
        try {
            JsonNode root = Json.read(FILE);
            root.path("commands").fields().forEachRemaining(c -> {
                Map<String, String> m = new TreeMap<>();
                c.getValue().fields().forEachRemaining(p -> m.put(p.getKey(), p.getValue().asText()));
                out.put(c.getKey(), m);
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    static void save(Map<String, Map<String, String>> all) {
        ObjectNode root = Json.object();
        root.put("contract", 1);
        root.put("note", "Recorded by CliContractTest (ContractSnapshot). Paths may be added; removing one breaks contract 1.");
        ObjectNode commands = root.putObject("commands");
        all.forEach((c, m) -> {
            ObjectNode o = commands.putObject(c);
            m.forEach(o::put);
        });
        try {
            Files.createDirectories(FILE.getParent());
            Files.writeString(FILE, PyJson.pyJson(root, 1) + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
