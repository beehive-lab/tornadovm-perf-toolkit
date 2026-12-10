// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Sessions from elsewhere are untrusted: they must not reach outside their folder or delete other data. */
class SessionStoreTest {
    @TempDir
    Path tmp;

    SessionStore store() { return new SessionStore(tmp.resolve("data/sessions")); }

    Path zip(String id, String json, String... extra) throws Exception {
        Path archive = tmp.resolve("shared.zip");
        try (OutputStream out = Files.newOutputStream(archive); ZipOutputStream z = new ZipOutputStream(out)) {
            z.putNextEntry(new ZipEntry(id + "/session.json"));
            z.write(json.getBytes(StandardCharsets.UTF_8));
            for (String e : extra) {
                z.putNextEntry(new ZipEntry(e));
                z.write("x".getBytes(StandardCharsets.UTF_8));
            }
        }
        return archive;
    }

    @ParameterizedTest
    @ValueSource(strings = {"..", ".", ".hidden", "a/b", "a\\b", "", "../x", "C:x"})
    void idsStayInsideTheStore(String bad) {
        assertThrows(IllegalArgumentException.class, () -> store().path(bad));
    }

    @Test
    void sessionsRoundTripInThePythonLayout() throws Exception {
        SessionStore s = store();
        Session a = s.create("MatMul · CUDA 0:0", "run", Session.COMPLETED);
        assertTrue(a.id().matches("\\d{8}-\\d{6}-matmul-cuda-0-0-[0-9a-f]{4}"));
        assertTrue(a.created().matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{6}\\+00:00"));
        a.json().put("unknown_field", "kept");
        s.save(a);
        Session back = s.get(a.id());
        assertEquals("kept", back.json().get("unknown_field").asText());
        assertEquals(List.of(a.id()), s.list().stream().map(Session::id).toList());
    }

    @Test
    void artifactPathsCannotPointOutside() throws Exception {
        SessionStore s = store();
        String id = "20260101-000000-evil-0001";
        Path archive = zip(id, "{\"id\":\"" + id + "\",\"name\":\"evil\",\"artifacts\":["
                + "{\"tool\":\"tornado-profiler\",\"kind\":\"profile\",\"path\":\"/etc/passwd\"},"
                + "{\"tool\":\"tornado-profiler\",\"kind\":\"profile\",\"path\":\"../../secret.txt\"},"
                + "{\"tool\":\"app\",\"kind\":\"log\",\"path\":\"pass-1/stdout.log\"}]}");
        Session imported = s.importZip(archive, false);
        assertEquals("zip:shared.zip", imported.origin());
        assertEquals(1, imported.artifacts().size());
        assertThrows(IllegalArgumentException.class, () -> s.artifactPath(id, "../../secret.txt"));
    }

    @Test
    void zipSlipAndForeignSessionsAreRefused() throws Exception {
        SessionStore s = store();
        String id = "20260101-000000-a-0001";
        assertThrows(IllegalArgumentException.class, () -> s.importZip(zip(id, "{}", "../escape.txt"), false));
        assertThrows(IllegalArgumentException.class, () -> s.importZip(zip(id, "{\"id\":\"20260101-000000-b-0002\"}"), false));
        assertTrue(s.list().isEmpty());
        assertFalse(Files.exists(tmp.resolve("escape.txt")));
    }

    @Test
    void aCraftedChildCannotDeleteOtherData() throws Exception {
        SessionStore s = store();
        Files.writeString(s.root().getParent().resolve("projects.json"), "{}");
        Session mine = s.create("mine", "run", Session.COMPLETED);
        String id = "20260101-000000-evil-0001";
        s.importZip(zip(id, "{\"id\":\"" + id + "\",\"name\":\"evil\",\"kind\":\"comparison\",\"status\":\"completed\","
                + "\"children\":[\"..\",\".\",\"" + mine.id() + "\"]}"), false);
        Cleanup.apply(s, Cleanup.plan(s, List.of(id), false, null, List.of()));
        assertTrue(Files.exists(s.root().getParent().resolve("projects.json")));
        assertTrue(Files.exists(s.path(mine.id())));  // listed as a child, but not one of its runs
        assertFalse(Files.exists(s.path(id)));
    }

    @Test
    void exportHidesEnvironmentValues() throws Exception {
        SessionStore s = store();
        Session a = s.create("run", "run", Session.COMPLETED);
        a.config().putObject("env").put("API_KEY", "s3cr3t");
        s.save(a);
        Files.write(s.path(a.id()).resolve("recording.jfr"), new byte[]{1, 2, 3});
        List<String> notes = new java.util.ArrayList<>();
        Path dest = s.exportZip(a.id(), tmp.resolve("out.zip"), "", notes);
        try (ZipFile z = new ZipFile(dest.toFile())) {
            String json = new String(z.getInputStream(z.getEntry(a.id() + "/session.json")).readAllBytes(), StandardCharsets.UTF_8);
            assertFalse(json.contains("s3cr3t"));
            assertTrue(json.contains(SessionStore.REDACTED) && json.contains("API_KEY"));
        }
        assertTrue(notes.get(0).contains("JFR"));
        assertEquals("s3cr3t", s.get(a.id()).config().get("env").get("API_KEY").asText());
    }

    @Test
    void cleanupRules() throws Exception {
        SessionStore s = store();
        Session ok = s.create("ok", "run", Session.COMPLETED), bad = s.create("bad", "run", Session.FAILED);
        Session old = s.create("old", "run", Session.COMPLETED);
        old.json().put("created", OffsetDateTime.now(ZoneOffset.UTC).minusDays(40).toString());
        old.target().put("key", "cuda:0:0");
        s.save(old);
        Session pinned = s.create("pinned", "run", Session.COMPLETED);
        pinned.json().put("created", OffsetDateTime.now(ZoneOffset.UTC).minusDays(40).toString());
        pinned.target().put("key", "ptx:0:0");
        s.save(pinned);
        Baselines.set(s, pinned.id());
        Cleanup.Plan plan = Cleanup.plan(s, List.of(), true, 30.0, List.of());
        assertEquals(java.util.Set.of(bad.id(), old.id()), plan.delete().stream().map(d -> d.get("id").asText()).collect(java.util.stream.Collectors.toSet()));
        assertEquals("pinned as a baseline", plan.keep().get(0).get("reason").asText());
        Cleanup.apply(s, plan);
        assertEquals(java.util.Set.of(ok.id(), pinned.id()), s.list().stream().map(Session::id).collect(java.util.stream.Collectors.toSet()));
        ObjectNode busy = s.create("busy", "run", Session.RUNNING).json();
        assertThrows(IllegalArgumentException.class, () -> Cleanup.plan(s, List.of(busy.get("id").asText()), false, null, List.of()));
    }
}
