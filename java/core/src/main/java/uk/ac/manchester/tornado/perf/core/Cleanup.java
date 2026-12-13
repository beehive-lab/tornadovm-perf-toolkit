// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Deleting sessions in bulk. Sessions chosen by id are deleted as asked; sessions picked by a rule
 * (failed, older than) are kept when they are a baseline, running, or part of a group that stays.
 * Deleting a comparison or sweep deletes its own runs too.
 */
public final class Cleanup {
    private Cleanup() {}

    public record Plan(List<ObjectNode> delete, List<ObjectNode> keep) {
        public long bytes() { return delete.stream().mapToLong(d -> d.path("bytes").asLong()).sum(); }

        public ObjectNode toJson() {
            ObjectNode o = Json.object();
            ArrayNode d = o.putArray("delete");
            delete.forEach(d::add);
            ArrayNode k = o.putArray("keep");
            keep.forEach(k::add);
            o.put("count", delete.size()).put("bytes", bytes()).put("size", humanBytes(bytes()));
            return o;
        }
    }

    static OffsetDateTime created(Session s) {
        try {
            return OffsetDateTime.parse(s.created());
        } catch (DateTimeParseException e) {
            try {
                return java.time.LocalDateTime.parse(s.created()).atOffset(ZoneOffset.UTC);
            } catch (DateTimeParseException e2) {
                return OffsetDateTime.now(ZoneOffset.UTC);
            }
        }
    }

    public static Plan plan(SessionStore store, List<String> ids, boolean failed, Double olderThanDays,
                            Collection<String> running) {
        Map<String, Session> sessions = new LinkedHashMap<>();
        store.list().forEach(s -> sessions.put(s.id(), s));
        List<String> unknown = ids.stream().filter(i -> !sessions.containsKey(i)).toList();
        if (!unknown.isEmpty()) throw new IllegalArgumentException("No such session: " + String.join(", ", unknown));
        Set<String> busy = new TreeSet<>(running);
        sessions.values().forEach(s -> { if (s.status().equals(Session.RUNNING) || s.status().equals(Session.PENDING)) busy.add(s.id()); });
        List<String> chosenBusy = ids.stream().filter(busy::contains).toList();
        if (!chosenBusy.isEmpty()) throw new IllegalArgumentException("Still running: " + String.join(", ", chosenBusy) + ". Stop it first.");

        Map<String, String> reasons = new LinkedHashMap<>();
        ids.forEach(i -> reasons.put(i, "chosen"));
        Map<String, String> byRule = new LinkedHashMap<>();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        for (Session s : sessions.values()) {
            if (failed && (s.status().equals(Session.FAILED) || s.status().equals(Session.CANCELLED))) byRule.putIfAbsent(s.id(), s.status());
            if (olderThanDays != null && Duration.between(created(s), now).toSeconds() > olderThanDays * 86400) {
                byRule.putIfAbsent(s.id(), "older than " + trim(olderThanDays) + " days");
            }
        }
        List<ObjectNode> keep = new ArrayList<>();
        for (Map.Entry<String, String> e : byRule.entrySet()) {
            String id = e.getKey();
            if (reasons.containsKey(id)) continue;
            Session s = sessions.get(id);
            String why = busy.contains(id) ? "still running" : Baselines.isBaseline(store, s) ? "pinned as a baseline"
                    : !s.parent().isEmpty() && sessions.containsKey(s.parent()) && !reasons.containsKey(s.parent())
                    && !byRule.containsKey(s.parent()) ? "part of " + sessions.get(s.parent()).name() + ", which stays" : null;
            if (why != null) {
                ObjectNode k = Json.object();
                k.put("id", id).put("name", s.name()).put("reason", why);
                keep.add(k);
            } else {
                reasons.put(id, e.getValue());
            }
        }
        for (String id : new ArrayList<>(reasons.keySet())) {  // a group takes its own runs with it
            for (String child : sessions.get(id).children()) {
                Session c = sessions.get(child);
                if (c != null && !reasons.containsKey(child) && c.parent().equals(id)) {
                    reasons.put(child, "part of " + sessions.get(id).name());
                }
            }
        }
        List<ObjectNode> delete = new ArrayList<>();
        reasons.forEach((id, why) -> {
            Session s = sessions.get(id);
            ObjectNode d = Json.object();
            d.put("id", id).put("name", s.name()).put("kind", s.kind()).put("status", s.status()).put("created", s.created())
                    .put("bytes", SessionStore.size(store.path(id))).put("reason", why).put("baseline", Baselines.isBaseline(store, s));
            delete.add(d);
        });
        delete.sort((a, b) -> b.path("created").asText().compareTo(a.path("created").asText()));
        return new Plan(delete, keep);
    }

    /** Delete what the plan says; clears their baselines and removes them from groups that stay. */
    public static ObjectNode apply(SessionStore store, Plan plan) throws IOException {
        Set<String> gone = new TreeSet<>();
        plan.delete().forEach(d -> gone.add(d.path("id").asText()));
        for (ObjectNode d : plan.delete()) {
            if (d.path("baseline").asBoolean()) {
                try {
                    Baselines.clear(store, d.path("id").asText());
                } catch (IOException | RuntimeException ignored) {
                    Log.swallowed(ignored);
                    // already gone
                }
            }
        }
        for (Session s : store.list()) {
            if (!gone.contains(s.id()) && s.children().stream().anyMatch(gone::contains)) {
                s.children(s.children().stream().filter(c -> !gone.contains(c)).toList());
                store.save(s);
            }
        }
        for (String id : gone) store.delete(id);
        ObjectNode o = Json.object();
        o.set("deleted", Json.toArray(new ArrayList<>(gone)));
        o.put("count", gone.size()).put("bytes", plan.bytes()).put("size", humanBytes(plan.bytes()));
        return o;
    }

    public static String humanBytes(double n) {
        for (String unit : List.of("B", "KB", "MB", "GB")) {
            if (n < 1024 || unit.equals("GB")) return unit.equals("B") ? String.format("%.0f %s", n, unit) : String.format("%.1f %s", n, unit);
            n /= 1024;
        }
        return String.format("%.1f GB", n);
    }

    private static String trim(double d) { return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d); }
}
