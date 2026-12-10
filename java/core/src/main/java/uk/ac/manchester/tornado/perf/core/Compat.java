// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.toml.TomlMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The compatibility matrix: which tool works with which target, read from matrix.toml (first match wins). */
public final class Compat {
    private Compat() {}

    public record Support(String status, String captures, String reason, boolean verified) {
        public ObjectNode toJson() {
            ObjectNode o = Json.object();
            o.put("status", status).put("captures", captures).put("reason", reason).put("verified", verified);
            return o;
        }
    }

    private static final Set<String> STATUSES = Set.of("supported", "partial", "unsupported");
    private static final Map<String, String> FILTERS = Map.of("os", "os", "backends", "backend", "vendors", "vendor",
            "device_types", "device_type", "host_vendors", "host_vendor");
    private static volatile List<JsonNode> rules;
    private static volatile JsonNode help;

    static JsonNode resource(String name) {
        try (InputStream in = Compat.class.getResourceAsStream("/tornado-perf/compat/" + name)) {
            if (in == null) throw new IllegalStateException("missing resource " + name);
            return new TomlMapper().readTree(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static List<JsonNode> rules() {
        if (rules == null) {
            List<JsonNode> out = new ArrayList<>();
            int i = 0;
            for (JsonNode r : resource("matrix.toml").path("rule")) {
                if (!STATUSES.contains(Json.text(r, "status")) || !Tools.names().containsKey(Json.text(r, "tool"))) {
                    throw new IllegalStateException("matrix rule " + i + " is invalid: " + r);
                }
                for (Map.Entry<String, Set<String>> f : Backends.FILTER_VALUES.entrySet()) {
                    JsonNode v = r.get(f.getKey());
                    if (v == null || "*".equals(v.asText(null))) continue;
                    for (String s : Json.strings(v)) {
                        if (!s.equals("*") && !f.getValue().contains(s)) {
                            throw new IllegalStateException("matrix rule " + i + ": unknown " + f.getKey() + " value '" + s + "'");
                        }
                    }
                }
                out.add(r);
                i++;
            }
            rules = List.copyOf(out);
        }
        return rules;
    }

    private static boolean matches(JsonNode rule, Map<String, String> values) {
        for (Map.Entry<String, String> f : FILTERS.entrySet()) {
            JsonNode allowed = rule.get(f.getKey());
            if (allowed == null || allowed.isNull() || "*".equals(allowed.asText(null))) continue;
            List<String> list = Json.strings(allowed);
            if (list.contains("*")) continue;
            if (!list.contains(values.get(f.getValue()))) return false;
        }
        return true;
    }

    public static Support evaluate(String toolId, Target target, String os, String hostVendor) {
        Map<String, String> values = Map.of("os", os, "backend", target.backend, "vendor", target.vendor,
                "device_type", target.deviceType, "host_vendor", hostVendor == null ? "other" : hostVendor);
        for (JsonNode r : rules()) {
            if (Json.text(r, "tool").equals(toolId) && matches(r, values)) {
                return new Support(Json.text(r, "status"), Json.text(r, "captures"), Json.text(r, "reason"),
                        r.path("verified").asBoolean(false));
            }
        }
        return new Support("unsupported", "", "No compatibility rule for this combination.", false);
    }

    public static ObjectNode installHelp(String toolId) {
        if (help == null) help = resource("install_help.toml");
        JsonNode entry = help.get(toolId);
        ObjectNode o = entry != null && entry.isObject() ? ((ObjectNode) entry).deepCopy() : Json.object();
        if (!o.has("url")) o.put("url", "");
        if (!o.has("steps")) o.putArray("steps");
        return o;
    }
}
