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
 * The Java advisor gives the same findings as the Python one: sessions recorded by the Python
 * edition and its findings (java/tools/make_advisor_parity.py) are compared field by field.
 */
class AdvisorParityTest {
    static final Path FIXTURES = Path.of(System.getProperty("user.dir")).resolve("src/test/resources/parity/advisor");

    @TempDir
    Path tmp;

    @Test
    void sameFindingsAsPython() throws Exception {
        Path sessions = tmp.resolve("sessions");
        try (Stream<Path> w = Files.walk(FIXTURES.resolve("sessions"))) {
            for (Path p : w.toList()) {
                Path out = sessions.resolve(FIXTURES.resolve("sessions").relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(out);
                else Files.copy(p, out, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        SessionStore store = new SessionStore(sessions);
        JsonNode expected = Json.read(FIXTURES.resolve("expected.json"));
        int findings = 0;
        Iterator<Map.Entry<String, JsonNode>> it = expected.get("ids").fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            JsonNode want = expected.get("advice").get(e.getKey());
            JsonNode got = Advisor.adviseSession(store, e.getValue().asText(), null);
            same(want, got, e.getKey());
            for (JsonNode r : want.get("runs")) findings += r.get("findings").size();
        }
        assertTrue(findings > 30, "fixtures cover " + findings + " findings");

        // the Compare page: rows and hints (those covered by a finding left out)
        java.util.List<Session> children = new java.util.ArrayList<>();
        for (String c : store.get(expected.get("ids").get("comparison").asText()).children()) children.add(store.get(c));
        com.fasterxml.jackson.databind.node.ObjectNode cmp = Comparison.compare(children);
        cmp.set("hints_shown", Comparison.dropCovered(cmp.get("hints"), Advisor.adviseSession(store, expected.get("ids").get("comparison").asText(), null)));
        same(expected.get("comparison"), cmp, "comparison");
        // before/after
        expected.get("diffs").fields().forEachRemaining(d -> {
            String[] ab = d.getKey().split("->");
            try {
                same(d.getValue(), Comparison.diff(store.get(expected.get("ids").get(ab[0]).asText()),
                        store.get(expected.get("ids").get(ab[1]).asText())), "diff " + d.getKey());
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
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
}
