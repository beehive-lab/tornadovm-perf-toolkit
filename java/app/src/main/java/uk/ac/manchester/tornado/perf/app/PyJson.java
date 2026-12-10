// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import uk.ac.manchester.tornado.perf.core.Adapters;
import uk.ac.manchester.tornado.perf.core.Advisor;
import uk.ac.manchester.tornado.perf.core.Apps;
import uk.ac.manchester.tornado.perf.core.Attach;
import uk.ac.manchester.tornado.perf.core.Baselines;
import uk.ac.manchester.tornado.perf.core.Cleanup;
import uk.ac.manchester.tornado.perf.core.Comparison;
import uk.ac.manchester.tornado.perf.core.Environment;
import uk.ac.manchester.tornado.perf.core.Goals;
import uk.ac.manchester.tornado.perf.core.Json;
import uk.ac.manchester.tornado.perf.core.ToolOptions;
import uk.ac.manchester.tornado.perf.core.Probes;
import uk.ac.manchester.tornado.perf.core.Projects;
import uk.ac.manchester.tornado.perf.core.PyFormat;
import uk.ac.manchester.tornado.perf.core.Remote;
import uk.ac.manchester.tornado.perf.core.RunConfig;
import uk.ac.manchester.tornado.perf.core.Runner;
import uk.ac.manchester.tornado.perf.core.Session;
import uk.ac.manchester.tornado.perf.core.SessionStore;
import uk.ac.manchester.tornado.perf.core.Settings;
import uk.ac.manchester.tornado.perf.core.Shell;
import uk.ac.manchester.tornado.perf.core.Sweeps;
import uk.ac.manchester.tornado.perf.core.Target;
import uk.ac.manchester.tornado.perf.core.Trace;
import uk.ac.manchester.tornado.perf.core.Validation;

/** JSON as Python's json.dumps writes it (ensure_ascii, ": " and ", "): the format of {@code tornado-perf --json}. */
final class PyJson {
    private PyJson() {}

    static String pyJson(JsonNode n, int indent) {
        StringBuilder sb = new StringBuilder();
        pyJson(sb, n, indent, 0);
        return sb.toString();
    }

    private static void pyJson(StringBuilder sb, JsonNode n, int indent, int level) {
        if (n == null || n.isNull() || n.isMissingNode()) {
            sb.append("null");
        } else if (n.isTextual()) {
            pyString(sb, n.asText());
        } else if (n.isBoolean()) {
            sb.append(n.asBoolean() ? "true" : "false");
        } else if (n.isIntegralNumber()) {
            sb.append(n.bigIntegerValue());
        } else if (n.isNumber()) {
            double d = n.doubleValue();
            sb.append(Double.isNaN(d) ? "NaN" : Double.isInfinite(d) ? (d > 0 ? "Infinity" : "-Infinity") : PyFormat.repr(d));
        } else if (n.isArray() || n.isObject()) {
            boolean obj = n.isObject();
            if (n.isEmpty()) {
                sb.append(obj ? "{}" : "[]");
                return;
            }
            sb.append(obj ? '{' : '[');
            String pad = indent < 0 ? "" : "\n" + " ".repeat(indent * (level + 1));
            boolean first = true;
            if (obj) {
                for (var it = n.fields(); it.hasNext(); ) {
                    var e = it.next();
                    sb.append(first ? "" : ",").append(indent < 0 && !first ? " " : "").append(pad);
                    pyString(sb, e.getKey());
                    sb.append(": ");
                    pyJson(sb, e.getValue(), indent, level + 1);
                    first = false;
                }
            } else {
                for (JsonNode x : n) {
                    sb.append(first ? "" : ",").append(indent < 0 && !first ? " " : "").append(pad);
                    pyJson(sb, x, indent, level + 1);
                    first = false;
                }
            }
            if (indent >= 0) sb.append('\n').append(" ".repeat(indent * level));
            sb.append(obj ? '}' : ']');
        } else {
            sb.append(n.toString());
        }
    }

    private static void pyString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20 || c > 0x7e) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        sb.append('"');
    }
}
