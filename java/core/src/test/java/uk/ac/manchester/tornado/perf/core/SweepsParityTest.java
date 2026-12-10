// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Sweeps on recorded sessions, compared with the expected results (-Dtornado.perf.updateFixtures=true rewrites them). */
class SweepsParityTest {
    static final Path FIXTURES = Path.of(System.getProperty("user.dir")).resolve("src/test/resources/parity/sweeps");

    @TempDir
    Path tmp;

    static JsonNode norm(JsonNode n) throws Exception {
        return Json.MAPPER.readTree(Json.MAPPER.writeValueAsString(n));
    }

    @Test
    void sweepResultsAsExpected() throws Exception {
        SessionStore store = new SessionStore(Golden.copyTree(FIXTURES.resolve("sessions"), tmp.resolve("sessions")));
        try (Golden g = new Golden(FIXTURES.resolve("expected.json"))) {
            Iterator<Map.Entry<String, JsonNode>> it = g.want("/results").fields();
            int n = 0;
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                Session parent = store.get(e.getKey());
                List<Session> children = new ArrayList<>();
                for (String c : parent.children()) children.add(store.get(c));
                g.check("/results/" + Golden.key(e.getKey()), Sweeps.result(parent, children), (w, x) -> {
                    try {
                        assertEquals(norm(w), norm(x), e.getKey());
                    } catch (Exception ex) {
                        throw new IllegalStateException(ex);
                    }
                });
                n++;
            }
            assertEquals(5, n);
        }
    }

    @Test
    void valuesAndSettingsAsInPython() throws Exception {
        JsonNode expected = Json.read(FIXTURES.resolve("expected.json"));
        expected.get("parse_values").fields().forEachRemaining(e ->
                assertEquals(Json.strings(e.getValue()), Sweeps.parseValues(e.getKey()), e.getKey()));
        assertThrows(IllegalArgumentException.class, () -> Sweeps.parseValues("8..64x1"));
        RunConfig base = new RunConfig();
        base.appArgs = List.of("--size", "{size}", "{wg}");
        base.baselineArgs = List.of("{size}");
        base.jvmOptions = List.of("-Dn={size}");
        for (JsonNode a : expected.get("apply")) {
            Sweeps.Spec spec = Sweeps.Spec.fromJson(a.get("spec"));
            Target t = a.get("target").asText().equals("java") ? Target.JAVA_BASELINE : new Target("ptx", "nvidia", "gpu", "GPU");
            RunConfig c = spec.apply(base, a.get("value").asText(), t);
            String what = a.get("spec").toString();
            assertEquals(Json.strings(a.get("app_args")), c.appArgs, what);
            assertEquals(Json.strings(a.get("baseline_args")), c.baselineArgs, what);
            assertEquals(Json.strings(a.get("jvm_options")), c.jvmOptions, what);
            assertEquals(a.get("warmup_runs").asInt(), c.warmupRuns, what);
            assertEquals(a.get("repetitions").asInt(), c.repetitions, what);
            assertEquals(a.get("sweep_value").asText(), c.sweepValue, what);
        }
        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> new Sweeps.Spec("tile", List.of("4"), "arg", "").apply(base, "4", Target.JAVA_BASELINE));
        assertTrue(missing.getMessage().contains("Add {tile} to the application arguments"));
        assertThrows(IllegalArgumentException.class, () -> new Sweeps.Spec("x", List.of(" "), "arg", ""));
        assertThrows(IllegalArgumentException.class, () -> new Sweeps.Spec("x", List.of("1"), "jvm", "-Dx=1"));
        assertThrows(IllegalArgumentException.class, () -> new Sweeps.Spec("x", List.of("1"), "setting", "timeout_s"));
    }

    @Test
    void aSweepRunsEveryValueOnEveryDevice() throws Exception {
        RunnerTest rt = new RunnerTest();
        rt.tmp = tmp;
        rt.setUp();
        RunConfig c = rt.app("{size}");
        Sweeps.Spec spec = Sweeps.Spec.fromJson((ObjectNode) Json.MAPPER.readTree("{\"parameter\": \"size\", \"values\": \"256..1024x2\"}"));
        Session parent = Sweeps.start(rt.runner, rt.env, c, List.of(rt.env.target("opencl:1:0"), rt.env.target("ptx:2:0")),
                List.of("tornado-profiler"), spec, true);
        assertEquals(Session.COMPLETED, parent.status(), parent.message());
        assertEquals(6, parent.children().size());
        List<Session> children = new ArrayList<>();
        for (String id : parent.children()) children.add(rt.runner.store.get(id));
        assertTrue(Json.strings(children.get(0).passes().get(0).get("command")).contains("--params=256"));
        JsonNode result = Sweeps.result(parent, children);
        assertEquals(List.of("256", "512", "1024"), Json.strings(result.get("values")));
        assertEquals(2, result.get("targets").size());
        // re-run: the same values on the same devices
        Session again = rt.runner.rerun(rt.env, parent.id(), null, false);
        Runner.Handle h = rt.runner.handles.get(again.id());
        if (h != null) Runner.join(h);
        Session done = rt.runner.store.get(again.id());
        assertEquals("sweep", done.kind());
        assertEquals(6, done.children().size(), done.message());
        assertTrue(Files.isDirectory(rt.runner.store.path(done.id())));
    }
}
