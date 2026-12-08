// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Options of the profiling tools (RunConfig.toolOptions: {tool: {key: value}}), as the command line (--tool-option
 * TOOL.KEY=VALUE) and the agent API (tool_options) set them; a port of tool_options.py. Each value goes into a tool's command
 * line or a JVM option string (settings=..., event=...), so only known keys and plain values are accepted.
 */
public final class ToolOptions {
    private ToolOptions() {}

    /** tool -> key -> {pattern of the value, what it is}. */
    static final Map<String, Map<String, String[]>> KNOWN = new LinkedHashMap<>();

    static {
        KNOWN.put("nsight-systems", Map.of("trace", new String[]{"[a-z0-9_-]+(,[a-z0-9_-]+)*", "nsys -t, e.g. cuda,nvtx or cuda,nvtx,osrt"}));
        KNOWN.put("vtune", Map.of("analysis", new String[]{"[a-z0-9-]+", "VTune analysis type, e.g. hotspots, gpu-hotspots, memory-access"}));
        KNOWN.put("uprof", Map.of("config", new String[]{"[a-z0-9_-]+", "AMD uProf collect config, e.g. tbp, assess"}));
        KNOWN.put("jfr", Map.of("settings", new String[]{"[A-Za-z0-9_-]+", "JFR settings name: default or profile"}));
        KNOWN.put("async-profiler", Map.of("event", new String[]{"[A-Za-z0-9_.:-]+", "async-profiler event, e.g. cpu, wall, alloc, lock"}));
    }

    public static List<String> validOptions() {
        List<String> out = new ArrayList<>();
        KNOWN.forEach((tool, keys) -> keys.keySet().forEach(k -> out.add(tool + "." + k)));
        return out;
    }

    /** options as {tool: {key: value}} with every key known and every value plain; IllegalArgumentException naming the valid keys otherwise. */
    public static ObjectNode check(JsonNode options) {
        ObjectNode out = Json.object();
        if (options == null || options.isNull()) return out;
        var tools = options.fields();
        while (tools.hasNext()) {
            var t = tools.next();
            if (!t.getValue().isObject()) throw new IllegalArgumentException("Tool options of " + t.getKey() + " must be key/value pairs.");
            var keys = t.getValue().fields();
            while (keys.hasNext()) {
                var k = keys.next();
                String[] known = KNOWN.getOrDefault(t.getKey(), Map.of()).get(k.getKey());
                if (known == null) {
                    throw new IllegalArgumentException("Unknown tool option " + t.getKey() + "." + k.getKey() + "; the options are "
                            + String.join(", ", validOptions()) + ".");
                }
                String text = k.getValue().isTextual() ? k.getValue().asText() : k.getValue().toString();
                if (!Pattern.compile(known[0]).matcher(text).matches()) {
                    throw new IllegalArgumentException("Tool option " + t.getKey() + "." + k.getKey() + "=" + text + ": expected " + known[1] + ".");
                }
                (out.has(t.getKey()) ? (ObjectNode) out.get(t.getKey()) : out.putObject(t.getKey())).put(k.getKey(), text);
            }
        }
        return out;
    }

    static final Pattern OPTION = Pattern.compile("([a-z0-9-]+)\\.([a-z_]+)=(.*)");

    /** TOOL.KEY=VALUE (the command line's --tool-option) -> {tool, key, value}. */
    public static String[] parse(String text) {
        Matcher m = OPTION.matcher(text.strip());
        if (!m.matches()) {
            throw new IllegalArgumentException("--tool-option " + text + ": write TOOL.KEY=VALUE, e.g. nsight-systems.trace=cuda,nvtx,osrt; the options are "
                    + String.join(", ", validOptions()) + ".");
        }
        return new String[]{m.group(1), m.group(2), m.group(3)};
    }

    /** The --tool-option arguments for options (sorted, as the command line takes them). */
    public static List<String> toArguments(JsonNode options) {
        List<String> out = new ArrayList<>();
        if (options == null || !options.isObject()) return out;
        TreeMap<String, TreeMap<String, String>> sorted = new TreeMap<>();
        options.fields().forEachRemaining(t -> {
            TreeMap<String, String> keys = sorted.computeIfAbsent(t.getKey(), x -> new TreeMap<>());
            t.getValue().fields().forEachRemaining(k -> keys.put(k.getKey(), k.getValue().asText()));
        });
        sorted.forEach((tool, keys) -> keys.forEach((k, v) -> out.add("--tool-option=" + tool + "." + k + "=" + v)));
        return out;
    }
}
