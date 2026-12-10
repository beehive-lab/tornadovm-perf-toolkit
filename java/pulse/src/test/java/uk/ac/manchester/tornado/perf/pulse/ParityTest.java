// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.pulse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Java TornadoPulse gives the same numbers as the TornadoPulse Python package on the same profiler logs
 * (expected-*.json were written by it).
 */
class ParityTest {
    static final Path ROOT = Path.of(System.getProperty("user.dir")).resolve("../..").normalize();
    static final ObjectMapper M = new ObjectMapper();

    @ParameterizedTest
    @CsvSource({"sample, java/app/src/main/resources/tornado-perf/examples/sample-profile.json",
            "prof, packages/tornadovm-pulse/example_logs/prof.json"})
    void sameResultsAsPython(String name, String log) throws Exception {
        JsonNode expected;
        try (InputStream in = getClass().getResourceAsStream("/parity/expected-" + name + ".json")) {
            expected = M.readTree(in);
        }
        ProfileData p = ProfileData.fromFile(ROOT.resolve(log));
        assertEquals(M.convertValue(expected.get("task_graphs"), List.class), p.taskGraphs());
        assertEquals(M.convertValue(expected.get("devices"), List.class), p.devices());
        assertEquals(M.convertValue(expected.get("backends"), List.class), p.backends());
        assertEquals(expected.get("instances").asInt(), p.instances);
        assertEquals(expected.get("executions").asInt(), p.records.size());
        assertEquals(expected.get("stats_rows").asInt(), p.stats.size());
        same(expected.get("totals"), M.valueToTree(p.totals()), "totals");
        for (int i = 0; i < expected.get("stats_head").size(); i++) {
            JsonNode e = expected.get("stats_head").get(i);
            ProfileData.Stat s = p.stats.get(i);
            assertEquals(e.get("Task Graph").asText(), s.graph(), "stat " + i);
            assertEquals(e.get("Task").asText(), s.task(), "stat " + i);
            assertEquals(e.get("Metric").asText(), s.metric(), "stat " + i);
            assertEquals(e.get("Count").asInt(), s.count(), "stat " + i);
            close(e.get("Mean"), s.mean(), "mean " + i);
            close(e.get("GeoMean"), s.geomean(), "geomean " + i);
            close(e.get("Median"), s.median(), "median " + i);
            close(e.get("CV(%)"), s.cv(), "cv " + i);
            close(e.get("Min"), s.min(), "min " + i);
            close(e.get("Max"), s.max(), "max " + i);
        }
        rows(expected.get("breakdown"), p.executionBreakdown(), "breakdown");
        rows(expected.get("copy"), p.copyAnalysis(), "copy");
        rows(expected.get("first_vs_warm"), p.firstVsWarm(), "first_vs_warm");
        rows(expected.get("summary"), p.summary(), "summary");
        List<Map<String, Object>> kernels = p.perTaskKernelTime();
        rows(expected.get("kernels_head"), kernels.subList(0, Math.min(20, kernels.size())), "kernels");
    }

    static void rows(JsonNode expected, List<Map<String, Object>> actual, String what) {
        assertEquals(expected.size(), actual.size(), what + " rows");
        for (int i = 0; i < expected.size(); i++) same(expected.get(i), M.valueToTree(actual.get(i)), what + " row " + i);
    }

    static void same(JsonNode expected, JsonNode actual, String what) {
        Iterator<Map.Entry<String, JsonNode>> it = expected.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            JsonNode a = actual.get(e.getKey());
            assertTrue(a != null, what + ": missing " + e.getKey());
            if (e.getValue().isNumber() || e.getValue().isNull()) close(e.getValue(), a.isNull() ? Double.NaN : a.asDouble(), what + "." + e.getKey());
            else assertEquals(e.getValue().asText(), a.asText(), what + "." + e.getKey());
        }
    }

    static void close(JsonNode expected, double actual, String what) {
        if (expected == null || expected.isNull()) {
            assertTrue(Double.isNaN(actual), what + ": expected NaN, got " + actual);
            return;
        }
        double e = expected.asDouble();
        assertEquals(e, actual, Math.max(1e-9, Math.abs(e) * 1e-9), what);
    }
}
