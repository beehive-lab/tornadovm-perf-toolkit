// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import uk.ac.manchester.tornado.perf.core.Correlation;
import uk.ac.manchester.tornado.perf.core.Golden;
import uk.ac.manchester.tornado.perf.core.Json;
import uk.ac.manchester.tornado.perf.core.Session;
import uk.ac.manchester.tornado.perf.pulse.Charts;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The session view: the per-task correlation and the async-profiler flame graph, compared with frozen expected results
 * (written by the retired Python edition; see core/src/test/resources/parity/README.md).
 */
class SessionViewParityTest {
    static final Path CORE = Path.of(System.getProperty("user.dir")).resolve("../core/src/test/resources/parity").normalize();
    static final Path FIXTURES = CORE.resolve("correlation");

    @TempDir
    Path tmp;

    @Test
    void sameCorrelationAsExpected() throws Exception {
        Path sessions = Golden.copyTree(CORE.resolve("advisor/sessions"), tmp.resolve("sessions"));
        Path settings = tmp.resolve("settings.json");
        Files.writeString(settings, "{\"sessions_dir\": " + Json.compact(sessions.toString()) + "}");
        Api api = new Api(settings, null);
        try (Golden g = new Golden(FIXTURES.resolve("expected.json"))) {
            JsonNode expected = g.want("");
            int rows = 0;
            for (var e : (Iterable<java.util.Map.Entry<String, JsonNode>>) () -> expected.get("sessions").fields()) {
                JsonNode got = ApiTest.call(api, "get_session", e.getKey(), "light").get("correlation");
                g.check("/sessions/" + Golden.key(e.getKey()), got, (w, x) -> assertEquals(Json.compact(w), Json.compact(x), e.getKey()));
                rows += got.get("rows").size();
            }
            assertTrue(rows >= 8, "fixtures cover " + rows + " rows");
            int i = 0;
            for (JsonNode c : expected.get("hand_made")) {
                ObjectNode data = Json.object();
                data.put("id", "x").put("name", "x");
                data.set("summaries", c.get("summaries").deepCopy());
                data.putArray("artifacts");
                int n = i++;
                g.check("/hand_made/" + n + "/correlation", Correlation.correlate(new Session(data)),
                        (w, x) -> assertEquals(Json.compact(w), Json.compact(x), "hand-made " + n));
            }
            expected.get("simple_names").fields().forEachRemaining(n -> g.check("/simple_names/" + Golden.key(n.getKey()),
                    Correlation.simpleName(n.getKey()), (w, x) -> assertEquals(w.asText(), x.asText(), n.getKey())));
        }
    }

    @Test
    void sameFlameGraphAsPython() throws Exception {
        JsonNode expected = Json.read(FIXTURES.resolve("expected.json"));
        for (JsonNode c : expected.get("icicle")) {
            JsonNode fig = Charts.icicle(c.get("collapsed").asText(), c.get("max_nodes").asInt());
            JsonNode t = fig.get("data").get(0);
            for (String k : List.of("ids", "labels", "parents", "values")) {
                assertEquals(Json.compact(c.get("trace").get(k)), Json.compact(t.get(k)), k + " (max " + c.get("max_nodes").asInt() + ")");
            }
            assertEquals("icicle", t.get("type").asText());
            assertEquals("async-profiler flame graph (heaviest frames)", fig.get("layout").get("title").get("text").asText());
        }
    }

    @Test
    void theSessionViewShowsTheFlameGraph() throws Exception {
        Path sessions = tmp.resolve("sessions");
        Path dir = Files.createDirectories(sessions.resolve("20261204-120000-flame-0001"));
        Files.copy(CORE.resolve("vendor/files/async-profiler.collapsed"), dir.resolve("profile.collapsed"));
        Files.writeString(dir.resolve("session.json"), """
                {"id": "20261204-120000-flame-0001", "name": "flame", "kind": "run", "status": "completed",
                 "artifacts": [{"tool": "async-profiler", "kind": "flamegraph", "path": "profile.collapsed", "label": "Collapsed stacks"}]}
                """);
        Path settings = tmp.resolve("settings.json");
        Files.writeString(settings, "{\"sessions_dir\": " + Json.compact(sessions.toString()) + "}");
        JsonNode res = ApiTest.call(new Api(settings, null), "get_session", "20261204-120000-flame-0001", "dark");
        JsonNode flame = res.get("figures").get("flame");
        assertEquals("icicle", flame.get("data").get(0).get("type").asText());
        assertEquals(600, flame.get("layout").get("height").asInt());
        assertEquals("rgba(0,0,0,0)", flame.get("layout").get("paper_bgcolor").asText());
        assertTrue(!res.get("correlation").get("has_tornado_data").asBoolean());
    }
}
