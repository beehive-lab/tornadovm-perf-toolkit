// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/** JSON helpers of the agent API: the subset of JSON Schema the tool definitions use, results kept under a size, numbers. */
final class AgentJson {
    private AgentJson() {}

    static Double num(JsonNode n, String f) {
        JsonNode v = n == null ? null : n.get(f);
        return v == null || !v.isNumber() ? null : v.asDouble();
    }

    static Double r(Double x, int digits) {
        if (x == null) return null;
        double f = Math.pow(10, digits);
        return Math.round(x * f) / f;
    }

    static Double ms(Double ns) {
        return ns == null || ns == 0 ? null : r(ns / 1e6, 3);
    }

    static void putNum(ObjectNode o, String k, Double v) {
        if (v == null) o.putNull(k); else o.put(k, v);
    }

    static String clip(String text, int n) {
        text = String.join(" ", text.strip().split("\\s+"));
        return text.length() <= n ? text : text.substring(0, n - 1) + "…";
    }

    static String sortedJson(JsonNode n) {
        if (n.isObject()) {
            List<String> names = new ArrayList<>();
            n.fieldNames().forEachRemaining(names::add);
            names.sort(null);
            StringBuilder sb = new StringBuilder("{");
            for (String k : names) sb.append(k).append(':').append(sortedJson(n.get(k))).append(',');
            return sb.append('}').toString();
        }
        return n.toString();
    }

    static boolean truthy(JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode()) return false;
        if (n.isTextual()) return !n.asText().isEmpty();
        if (n.isContainerNode()) return !n.isEmpty();
        if (n.isBoolean()) return n.asBoolean();
        return n.asDouble() != 0;
    }

    /** The subset of JSON Schema the tool definitions use, with errors that name the valid values. */
    static void validate(JsonNode value, JsonNode schema, String where) {
        JsonNode type = schema.get("type");
        if (type != null) {
            List<String> types = type.isArray() ? Json.strings(type) : List.of(type.asText());
            boolean ok = types.stream().anyMatch(t -> switch (t) {
                case "object" -> value.isObject();
                case "string" -> value.isTextual();
                case "integer" -> value.isIntegralNumber();
                case "number" -> value.isNumber();
                case "boolean" -> value.isBoolean();
                case "array" -> value.isArray();
                default -> false;
            });
            if (!ok) throw new AgentError("invalid-argument", where + " must be " + String.join(" or ", types) + ".");
        }
        if (schema.has("enum")) {
            List<String> values = Json.strings(schema.get("enum"));
            if (!values.contains(value.asText())) throw new AgentError("invalid-argument", where + " must be one of " + values + ".").valid(values);
        }
        if (value.isNumber()) {
            if (schema.has("minimum") && value.asDouble() < schema.get("minimum").asDouble()) {
                throw new AgentError("invalid-argument", where + " must be at least " + schema.get("minimum").asText() + ".");
            }
            if (schema.has("maximum") && value.asDouble() > schema.get("maximum").asDouble()) {
                throw new AgentError("invalid-argument", where + " must be at most " + schema.get("maximum").asText() + ".");
            }
        }
        if (value.isObject() && schema.has("properties")) {
            JsonNode props = schema.get("properties");
            for (String key : Json.strings(schema.get("required"))) {
                if (!value.has(key)) throw new AgentError("invalid-argument", where + "." + key + " is required.");
            }
            if (schema.has("additionalProperties") && schema.get("additionalProperties").isBoolean() && !schema.get("additionalProperties").asBoolean()) {
                TreeSet<String> unknown = new TreeSet<>();
                value.fieldNames().forEachRemaining(k -> { if (!props.has(k)) unknown.add(k); });
                if (!unknown.isEmpty()) {
                    List<String> valid = new ArrayList<>();
                    props.fieldNames().forEachRemaining(valid::add);
                    valid.sort(null);
                    throw new AgentError("invalid-argument", where + ": unknown argument(s) " + String.join(", ", unknown) + ".").valid(valid);
                }
            }
            value.fields().forEachRemaining(e -> { if (props.has(e.getKey())) validate(e.getValue(), props.get(e.getKey()), where + "." + e.getKey()); });
        }
        if (value.isArray() && schema.has("items")) {
            for (int i = 0; i < value.size(); i++) validate(value.get(i), schema.get("items"), where + "[" + i + "]");
        }
    }

    /** Keep a result under {@code limit} characters of JSON by shortening its longest lists. */
    public static ObjectNode trim(ObjectNode result, int limit) {
        if (Json.compact(result).length() <= limit) return result;
        ObjectNode out = result.deepCopy();
        TreeSet<String> truncated = new TreeSet<>();
        for (int round = 0; round < 40; round++) {
            List<Object[]> lists = new ArrayList<>();
            collect(out, "", lists);
            if (lists.isEmpty()) break;
            Object[] biggest = lists.stream().max(Comparator.comparingInt(x -> (Integer) x[0])).orElseThrow();
            ArrayNode node = (ArrayNode) biggest[2];
            int keep = Math.max(1, node.size() / 2);
            while (node.size() > keep) node.remove(node.size() - 1);
            truncated.add((String) biggest[1]);
            if (Json.compact(out).length() <= limit) break;
        }
        out.set("truncated", Json.toArray(new ArrayList<>(truncated)));
        return out;
    }

    private static void collect(JsonNode node, String path, List<Object[]> lists) {
        if (node.isArray() && node.size() > 1) lists.add(new Object[]{Json.compact(node).length(), path, node});
        if (node.isObject()) node.fields().forEachRemaining(e -> collect(e.getValue(), path.isEmpty() ? e.getKey() : path + "." + e.getKey(), lists));
        if (node.isArray()) for (int i = 0; i < node.size(); i++) collect(node.get(i), path.isEmpty() ? String.valueOf(i) : path + "." + i, lists);
    }
}
