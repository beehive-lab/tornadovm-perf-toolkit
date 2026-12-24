// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import uk.ac.manchester.tornado.perf.core.Json;
import uk.ac.manchester.tornado.perf.pulse.Charts;
import uk.ac.manchester.tornado.perf.viz.TornadoViz;
import uk.ac.manchester.tornado.perf.viz.VizCharts;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The TornadoViz page: viz_view. */
final class Viz {
    private Viz() {}

    private static final Map<String, Object[]> CACHE = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Object[]> e) { return size() > 8; }
    };

    /** A parsed bytecode log, cached by path and modification time. */
    static synchronized TornadoViz load(Path path) throws IOException {
        long mtime = Files.getLastModifiedTime(path).toMillis();
        Object[] hit = CACHE.get(path.toString());
        if (hit != null && (long) hit[0] == mtime) return (TornadoViz) hit[1];
        String text = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
        TornadoViz v = TornadoViz.load(text);
        if (v.taskGraphs.isEmpty()) {
            if (TornadoViz.isTable(text)) throw new IllegalArgumentException(TornadoViz.TABLE_HINT);
            List<String> sample = Arrays.stream(TornadoViz.ANSI.matcher(text).replaceAll("").split("\\R"))
                    .filter(l -> l.contains("bc:") || l.toLowerCase().contains("bytecode")).limit(3).toList();
            throw new IllegalArgumentException("No TornadoVM bytecode sections were found in " + path.getFileName() + ". "
                    + (sample.isEmpty() ? "The file has no bytecode lines (bc: ...)." : "Lines that look like bytecodes: " + String.join(" | ", sample)));
        }
        CACHE.put(path.toString(), new Object[]{mtime, v});
        return v;
    }

    /** viz_view(path, session_id, theme). */
    static ObjectNode view(Api api, JsonNode a) throws IOException {
        String theme = Pulse.arg(a, 2, "light");
        String given = Pulse.arg(a, 0, "");
        Path path = given.isEmpty() ? Pulse.sessionFile(api, Pulse.arg(a, 1, ""), "bytecodes") : Path.of(given);
        TornadoViz v = load(path);
        ObjectNode out = Json.object();
        out.put("path", path.toString());
        out.set("metrics", Json.MAPPER.valueToTree(v.summaryMetrics()));
        ObjectNode figs = out.putObject("figures");
        VizCharts.all(v).forEach((k, f) -> figs.set(k, Charts.themed(f, theme)));
        out.put("help", VizCharts.MEMORY_TIMELINE_HELP);
        out.set("tasks", Json.MAPPER.valueToTree(v.taskSummary()));
        out.set("bytecodes", Json.MAPPER.valueToTree(v.bytecodeView(2000)));
        out.set("devices", Json.MAPPER.valueToTree(v.devices()));
        return out;
    }
}
