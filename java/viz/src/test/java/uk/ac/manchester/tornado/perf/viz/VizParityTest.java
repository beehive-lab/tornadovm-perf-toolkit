// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.viz;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The Java TornadoViz gives the same results as the TornadoViz Python package on its example logs (viz.json). */
class VizParityTest {
    static final ObjectMapper M = new ObjectMapper();
    static final Path LOGS = Path.of(System.getProperty("user.dir")).resolve("../../packages/tornadoviz/tornadovm_bytecode_examples").normalize();

    @Test
    void sameResultsAsPython() throws Exception {
        JsonNode expected;
        try (InputStream in = getClass().getResourceAsStream("/parity/viz.json")) {
            expected = M.readTree(in);
        }
        Iterator<Map.Entry<String, JsonNode>> it = expected.fields();
        int logs = 0;
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            String name = e.getKey();
            String text = name.endsWith(" x2") ? Files.readString(LOGS.resolve(name.replace(" x2", ""))).repeat(2) : Files.readString(LOGS.resolve(name));
            TornadoViz v = TornadoViz.load(text);
            JsonNode want = e.getValue();
            same(want.get("metrics"), tree(v.summaryMetrics()), name + " metrics");
            same(want.get("tasks"), tree(v.taskSummary()), name + " task summary");
            same(want.get("bytecodes"), tree(v.bytecodeView(200)), name + " bytecodes");
            same(want.get("repeated"), tree(v.repeatedTransfers(10)), name + " repeated transfers");
            same(want.get("devices"), tree(v.devices()), name + " devices");
            same(want.get("objects").asInt(), v.memoryObjects.size(), name + " objects");

            Map<String, ObjectNode> figs = VizCharts.all(v);
            ObjectNode timeline = figs.get("memory_timeline");
            same(want.get("timeline").get("title").asText(), timeline.get("layout").get("title").get("text").asText(), name + " timeline title");
            same(want.get("timeline").get("ticktext"), timeline.get("layout").get("xaxis").get("ticktext"), name + " timeline ticks");
            Map<String, JsonNode> traces = new TreeMap<>();
            timeline.get("data").forEach(t -> traces.put(t.get("name").asText(), tree(points(t))));
            Map<String, JsonNode> wantTraces = new TreeMap<>();
            want.get("timeline").get("traces").fields().forEachRemaining(t -> wantTraces.put(t.getKey(), tree(t.getValue())));
            assertEquals(wantTraces, traces, name + " timeline points");

            ObjectNode usage = figs.get("memory_usage");
            want.get("usage").get("traces").fields().forEachRemaining(t -> {
                JsonNode got = null;
                for (JsonNode tr : usage.get("data")) if (tr.path("name").asText("").equals(t.getKey())) got = tr;
                assertTrue(got != null, name + " usage trace " + t.getKey());
                same(t.getValue().get("x"), got.get("x"), name + " usage x " + t.getKey());
                same(t.getValue().get("y"), got.get("y"), name + " usage y " + t.getKey());
            });
            List<String> flow = new ArrayList<>();
            figs.get("object_flow").get("data").forEach(t -> { if (t.has("name")) flow.add(t.get("name").asText()); });
            same(want.get("flow"), tree(flow), name + " object flow");
            same(want.get("flow_title").asText(), figs.get("object_flow").get("layout").get("title").get("text").asText(), name + " flow title");
            same(want.get("persistence"), pie(figs.get("object_persistence")), name + " persistence");
            same(want.get("distribution"), pie(figs.get("bytecode_distribution")), name + " distribution");
            JsonNode deps = figs.get("dependencies").get("data");
            List<String> edges = new ArrayList<>(), nodes = new ArrayList<>();
            if (deps.size() > 1) deps.get(1).get("hovertext").forEach(x -> edges.add(x.asText()));
            if (deps.size() > 2) deps.get(2).get("text").forEach(x -> nodes.add(x.asText()));
            edges.sort(null);
            nodes.sort(null);
            same(want.get("edges"), tree(edges), name + " dependency edges");
            same(want.get("nodes"), tree(nodes), name + " dependency nodes");
            logs++;
        }
        assertEquals(6, logs);
    }

    static void same(Object want, Object got, String what) {
        assertEquals(tree(want), tree(got), what);
    }

    static JsonNode tree(Object o) {
        try { return M.readTree(M.writeValueAsString(o)); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    static List<List<Object>> points(JsonNode t) {
        List<List<Object>> out = new ArrayList<>();
        for (int i = 0; i < t.get("x").size(); i++) out.add(List.of(M.convertValue(t.get("x").get(i), Object.class), t.get("y").get(i).asText()));
        out.sort(Comparator.comparing((List<Object> p) -> String.valueOf(p.get(0))).thenComparing(p -> String.valueOf(p.get(1))));
        return out;
    }

    static JsonNode pie(JsonNode f) {
        ObjectNode o = M.createObjectNode();
        if (f.get("data").isEmpty()) return o;
        JsonNode t = f.get("data").get(0);
        for (int i = 0; i < t.get("labels").size(); i++) o.set(t.get("labels").get(i).asText(), t.get("values").get(i));
        return o;
    }
}
