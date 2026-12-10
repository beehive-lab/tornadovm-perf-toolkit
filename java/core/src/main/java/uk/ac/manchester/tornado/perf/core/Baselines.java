// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;

/** A session pinned as the reference for its project (or trace name) and device (baselines.json). */
public final class Baselines {
    private Baselines() {}

    static String key(Session s) {
        return (s.project().isEmpty() ? s.name() : s.project()) + "|" + Json.text(s.target(), "key");
    }

    private static Path file(SessionStore store) { return store.root().resolve("baselines.json"); }

    static ObjectNode load(SessionStore store) {
        try {
            JsonNode n = Json.read(file(store));
            return n.isObject() ? (ObjectNode) n : Json.object();
        } catch (IOException | RuntimeException e) {
            return Json.object();
        }
    }

    public static Session set(SessionStore store, String id) throws IOException {
        Session s = store.get(id);
        if (!(s.kind().equals("run") || s.kind().equals("trace")) || !s.status().equals(Session.COMPLETED)) {
            throw new IllegalArgumentException("Only completed runs and traces can be baselines.");
        }
        ObjectNode data = load(store);
        data.put(key(s), s.id());
        Json.write(file(store), data);
        return s;
    }

    public static void clear(SessionStore store, String id) throws IOException {
        Session s = store.get(id);
        ObjectNode data = load(store);
        if (s.id().equals(Json.text(data, key(s)))) {
            data.remove(key(s));
            Json.write(file(store), data);
        }
    }

    public static boolean isBaseline(SessionStore store, Session s) { return s.id().equals(Json.text(load(store), key(s))); }

    /** The pinned baseline of this session's project/trace and device (not the session itself), or null. */
    public static Session baselineFor(SessionStore store, Session s) {
        String id = Json.text(load(store), key(s));
        if (id.isEmpty() || id.equals(s.id())) return null;
        try {
            return store.get(id);
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    /** What to compare a session with: its baseline, else the previous run. {session or null, "baseline"|"previous"|""} */
    public static Object[] referenceFor(SessionStore store, Session s) {
        Session base = baselineFor(store, s);
        if (base != null) return new Object[]{base, "baseline"};
        Session prev = Projects.previousRun(store, s);
        return prev != null ? new Object[]{prev, "previous"} : new Object[]{null, ""};
    }
}
