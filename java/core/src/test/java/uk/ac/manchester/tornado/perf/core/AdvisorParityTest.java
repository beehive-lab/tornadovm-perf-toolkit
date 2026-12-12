// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Iterator;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The advisor's findings on recorded sessions, compared field by field with the expected results (see
 * src/test/resources/parity/README.md; -Dtornado.perf.updateFixtures=true rewrites them).
 */
class AdvisorParityTest {
    static final Path FIXTURES = Path.of(System.getProperty("user.dir")).resolve("src/test/resources/parity/advisor");

    @TempDir
    Path tmp;

    @Test
    void sameFindingsAsExpected() throws Exception {
        SessionStore store = new SessionStore(Golden.copyTree(FIXTURES.resolve("sessions"), tmp.resolve("sessions")));
        try (Golden g = new Golden(FIXTURES.resolve("expected.json"))) {
            JsonNode expected = g.want("");
            int findings = 0;
            Iterator<Map.Entry<String, JsonNode>> it = expected.get("ids").fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                JsonNode got = Advisor.adviseSession(store, e.getValue().asText(), null);
                g.check("/advice/" + Golden.key(e.getKey()), got, (w, x) -> same(w, x, e.getKey()));
                for (JsonNode r : got.get("runs")) findings += r.get("findings").size();
            }
            assertTrue(findings > 30, "fixtures cover " + findings + " findings");

            // the Compare page: rows and hints (those covered by a finding left out)
            java.util.List<Session> children = new java.util.ArrayList<>();
            for (String c : store.get(expected.get("ids").get("comparison").asText()).children()) children.add(store.get(c));
            com.fasterxml.jackson.databind.node.ObjectNode cmp = Comparison.compare(children);
            cmp.set("hints_shown", Comparison.dropCovered(cmp.get("hints"), Advisor.adviseSession(store, expected.get("ids").get("comparison").asText(), null)));
            g.check("/comparison", cmp, (w, x) -> same(w, x, "comparison"));
            // before/after
            for (String d : AdvisorParityTest.iter(expected.get("diffs").fieldNames())) {
                String[] ab = d.split("->");
                JsonNode got = Comparison.diff(store.get(expected.get("ids").get(ab[0]).asText()), store.get(expected.get("ids").get(ab[1]).asText()));
                g.check("/diffs/" + Golden.key(d), got, (w, x) -> same(w, x, "diff " + d));
            }
        }
    }

    /** Equal JSON, numbers equal by value (Python writes 0 or 0.0 where Java may write the other). */
    static void same(JsonNode want, JsonNode got, String where) {
        if (want.isNumber() && got != null && got.isNumber()) {
            double w = want.asDouble(), g = got.asDouble();
            assertEquals(w, g, Math.max(1e-9, Math.abs(w) * 1e-9), where);
            return;
        }
        assertTrue(got != null, where + ": missing");
        if (want.isObject()) {
            assertTrue(got.isObject(), where + ": not an object: " + got);
            assertEquals(iter(want.fieldNames()), iter(got.fieldNames()), where + ": fields");
            want.fields().forEachRemaining(f -> same(f.getValue(), got.get(f.getKey()), where + "." + f.getKey()));
        } else if (want.isArray()) {
            assertEquals(want.size(), got.size(), where + ": length " + want + " vs " + got);
            for (int i = 0; i < want.size(); i++) same(want.get(i), got.get(i), where + "[" + i + "]");
        } else {
            assertEquals(want, got, where);
        }
    }

    static java.util.List<String> iter(Iterator<String> i) {
        java.util.List<String> out = new java.util.ArrayList<>();
        i.forEachRemaining(out::add);
        return out;
    }

    /** On Metal, the first-step kernel-bound advice also names simdgroup matrix operations when the kernel does not use them. */
    @Test
    void onMetalTheKernelBoundAdviceNamesSimdgroupMatrixOperations() throws Exception {
        SessionStore store = new SessionStore(Golden.copyTree(FIXTURES.resolve("sessions"), tmp.resolve("metal")));
        Path file = tmp.resolve("metal/naive/session.json");
        com.fasterxml.jackson.databind.node.ObjectNode s = (com.fasterxml.jackson.databind.node.ObjectNode) Json.read(file);
        ((com.fasterxml.jackson.databind.node.ObjectNode) s.get("target")).put("backend", "metal").put("vendor", "apple")
                .put("name", "Apple M4 Pro").put("runtime", "Metal").put("key", "metal:0:0");
        Json.write(file, s);
        JsonNode bound = null;
        for (JsonNode f : Advisor.adviseSession(store, "naive", null).path("runs").get(0).path("findings")) {
            if (f.path("id").asText().equals("kernel-bound")) bound = f;
        }
        assertTrue(bound != null, "no kernel-bound finding");
        assertTrue(bound.path("fix").asText().contains("tile the computation with the KernelContext API. Then use the GPU's matrix units, "
                + "which the generated kernel does not use yet: KernelContext simdgroup matrix operations on Metal"), bound.toString());
        assertEquals(false, bound.at("/evidence/matrix units").asBoolean(true));
        // the same session on the NVIDIA GPU it was recorded on: no simdgroup advice
        JsonNode ptx = Advisor.adviseSession(new SessionStore(Golden.copyTree(FIXTURES.resolve("sessions"), tmp.resolve("ptx"))), "naive", null);
        assertTrue(!ptx.toString().contains("simdgroup matrix operations on Metal"), ptx.toString());
    }
}
