// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/** What the agent API answers about a session: waiting with progress, the result with findings and diff, and the next actions. */
final class AgentResults {
    final AgentApi api;

    AgentResults(AgentApi api) {
        this.api = api;
    }

    ObjectNode waitView(String sid, JsonNode waitS, AgentApi.Progress progress, BooleanSupplier cancelled, int logLines) throws IOException {
        double wait = Math.min(waitS == null || waitS.isNull() ? AgentApi.DEFAULT_WAIT_S : waitS.asDouble(), api.policy.maxWaitS);
        long deadline = System.currentTimeMillis() + (long) (wait * 1000);
        while (true) {
            boolean here = api.runner.handles.containsKey(sid);
            if (!here && !api.guard.liveness(api.sessions.get(sid)).equals("elsewhere")) break;
            if (api.waitForever && here) deadline = System.currentTimeMillis() + 1000;  // one-shot command line: its own run ends first
            if (System.currentTimeMillis() >= deadline || cancelled.getAsBoolean()) break;
            if (progress != null && here) {
                ObjectNode p = progressOf(sid);
                progress.report(p.path("done").asDouble(), p.hasNonNull("total") ? p.get("total").asInt() : null, p.path("current").asText());
            }
            AgentApi.sleep(here ? 200 : 500);
        }
        return view(sid, logLines);
    }

    static String lastMarker(List<String> log) {
        for (int i = log.size() - 1; i >= 0; i--) {
            String line = log.get(i);
            if (line.startsWith("--- launch")) return line.replaceAll("^[- ]+|[- ]+$", "").strip();
        }
        return "";
    }

    ObjectNode progressOf(String sid) throws IOException {
        ObjectNode job = api.jobs.getOrDefault(sid, Json.object());
        Runner.Handle h = api.runner.handles.get(sid);
        Session s = api.sessions.get(sid);
        int done;
        String current;
        if (s.kind().equals("comparison") || s.kind().equals("sweep")) {
            done = s.children().size();
            current = "run " + (done + 1) + " of " + (job.has("total") ? job.get("total").asText() : "?");
            Runner.Handle child = h == null ? null : h.child();
            if (child != null) {
                String marker = lastMarker(child.tail(500));
                if (!marker.isEmpty()) current += ": " + marker;
            }
        } else {
            List<String> log = h == null ? List.of() : h.tail(500);
            long marks = log.stream().filter(x -> x.startsWith("--- launch")).count();
            done = (int) Math.max(0, marks - 1);
            current = lastMarker(log);
            if (current.isEmpty()) current = "starting";
        }
        ObjectNode out = Json.object();
        out.put("done", done);
        if (job.has("total")) out.set("total", job.get("total")); else out.putNull("total");
        out.put("current", current);
        if (job.has("started")) out.put("elapsed_s", Math.round((System.currentTimeMillis() - job.get("started").asLong()) / 100.0) / 10.0);
        else out.putNull("elapsed_s");
        return out;
    }

    static ObjectNode action(String tool, ObjectNode arguments, String why) {
        ObjectNode o = Json.object();
        o.put("tool", tool);
        o.set("arguments", arguments);
        o.put("why", why);
        return o;
    }

    ObjectNode view(String sid, int logLines) throws IOException {
        Session s = api.sessions.get(sid);
        Runner.Handle h = api.runner.handles.get(sid);
        if (h != null) {
            List<String> log = h.child() != null ? h.child().tail(Math.max(1, logLines)) : h.tail(Math.max(1, logLines));
            ObjectNode out = Json.object();
            out.put("session", sid).put("kind", s.kind()).put("status", Session.RUNNING);
            out.set("progress", progressOf(sid));
            out.set("recent_output", Json.toArray(logLines == 0 ? List.of() : log.stream().map(x -> x.length() > 300 ? x.substring(0, 300) : x).toList()));
            ArrayNode next = out.putArray("next_actions");
            next.add(action("job_status", AgentApi.args("session", sid, "wait_s", 30), "Wait for the result."));
            next.add(action("cancel", AgentApi.args("session", sid), "Stop it."));
            return out;
        }
        if (s.status().equals(Session.RUNNING) || s.status().equals(Session.PENDING)) {
            ObjectNode out = Json.object();
            out.put("session", sid).put("kind", s.kind());
            if (api.guard.liveness(s).equals("elsewhere")) {
                ObjectNode owner = api.guard.owner(sid);
                out.put("status", Session.RUNNING).put("elsewhere", true).put("note", "Running in another process ("
                        + (owner != null ? "agent server, pid " + owner.get("pid").asText() : "the desktop app or the command line")
                        + "); progress is not available here.");
                out.putArray("next_actions").add(action("job_status", AgentApi.args("session", sid, "wait_s", 30), "Wait for the result."));
                return out;
            }
            out.put("status", "interrupted").put("note", "It was running in a process that has ended; its results are incomplete.");
            out.putArray("next_actions").add(action("rerun", AgentApi.args("session", sid), "Run it again."));
            return out;
        }
        return result(s);
    }

    ObjectNode result(Session s) throws IOException {
        ObjectNode job = api.jobs.getOrDefault(s.id(), Json.object());
        ObjectNode out = Json.object();
        out.put("session", s.id()).put("kind", s.kind()).put("status", s.status());
        if (!s.message().isEmpty()) out.put("message", s.message().length() > 1200 ? s.message().substring(s.message().length() - 1200) : s.message());
        if (s.status().equals(Session.FAILED) && s.kind().equals("run")) out.set("output_tail", api.readOutput(AgentApi.args("session", s.id(), "tail", 15)).get("lines"));
        if (s.status().equals(Session.CANCELLED)) out.put("note", "Cancelled; results may be partial.");
        ObjectNode advice;
        if (s.kind().equals("comparison")) {
            List<Session> children = children(s);
            ObjectNode comp = Comparison.compare(children);
            ObjectNode c = out.putObject("comparison");
            ArrayNode rows = c.putArray("rows");
            for (int i = 0; i < children.size(); i++) {
                JsonNode row = comp.path("rows").get(i);
                ObjectNode o = rows.addObject();
                o.put("target", children.get(i).target().path("key").asText(""));
                o.set("label", row.path("label"));
                o.set("status", row.path("status"));
                AgentJson.putNum(o, "wall_time_s", AgentJson.r(AgentJson.num(row, "wall_time_s"), 4));
                AgentJson.putNum(o, "cv", AgentJson.r(AgentJson.num(row, "wall_time_cv"), 3));
                AgentJson.putNum(o, "speedup", AgentJson.r(AgentJson.num(row, "speedup"), 3));
            }
            c.set("baseline", comp.get("baseline"));
            advice = Advisor.adviseSession(api.sessions, s.id(), null);
            List<String> hints = new ArrayList<>();
            for (JsonNode hnt : Comparison.dropCovered(comp.get("hints"), advice)) if (hints.size() < 5) hints.add(hnt.path("text").asText());
            c.set("hints", Json.toArray(hints));
        } else if (s.kind().equals("sweep")) {
            List<Session> sweepChildren = children(s);
            ObjectNode sw = Sweeps.result(s, sweepChildren);
            ObjectNode o = out.putObject("sweep");
            o.set("parameter", sw.path("spec").path("parameter"));
            o.set("values", sw.get("values"));
            List<String> keys = new ArrayList<>();
            sw.path("targets").forEach(t -> keys.add(t.path("key").asText()));
            o.set("targets", Json.toArray(keys));
            ArrayNode rows = o.putArray("rows");
            for (JsonNode row : sw.path("rows")) {
                ObjectNode x = rows.addObject();
                x.set("value", row.get("value"));
                ObjectNode times = x.putObject("times_s");
                String fastest = null;
                double best = Double.MAX_VALUE;
                var fields = row.path("times").fields();
                while (fields.hasNext()) {
                    var f = fields.next();
                    Double v = f.getValue().isNumber() ? f.getValue().asDouble() : null;
                    AgentJson.putNum(times, f.getKey(), AgentJson.r(v, 4));
                    if (v != null && v != 0 && v < best) {
                        best = v;
                        fastest = f.getKey();
                    }
                }
                if (fastest == null) x.putNull("fastest"); else x.put("fastest", fastest);
                sweepPoint(x, sweepChildren, row.path("value").asText(""));
            }
            o.set("crossover", sw.get("crossover"));
            o.set("best_value", sw.get("best_value"));
            o.set("summary", sw.get("summary"));
            advice = Advisor.adviseSession(api.sessions, s.id(), null);
        } else {
            out.setAll(runSummary(s));
            JsonNode app = s.summaries() == null ? null : s.summaries().get("app");
            if (app != null && !app.isEmpty()) {
                ObjectNode o = out.putObject("app");
                ArrayNode metrics = o.putArray("metrics");
                for (JsonNode row : app.path("metrics").path("rows")) {
                    if (metrics.size() >= 10) break;
                    ObjectNode m = metrics.addObject();
                    m.set("metric", row.get("metric"));
                    AgentJson.putNum(m, "value", AgentJson.r(AgentJson.num(row, "value"), 3));
                    m.set("unit", row.get("unit"));
                }
                ArrayNode phases = o.putArray("phases");
                for (JsonNode p : app.path("steps").path("phases")) {
                    ObjectNode x = phases.addObject();
                    x.set("phase", p.get("phase"));
                    x.set("steps", p.get("steps"));
                    AgentJson.putNum(x, "median_ms", AgentJson.ms(AgentJson.num(p, "median_ns")));
                    AgentJson.putNum(x, "p90_ms", AgentJson.ms(AgentJson.num(p, "p90_ns")));
                    AgentJson.putNum(x, "first_ms", AgentJson.ms(AgentJson.num(p, "first_ns")));
                }
            }
            advice = Advisor.adviseSession(api.sessions, s.id(), null);
            Session before = null;
            String against = "";
            String rerunOf = job.path("rerun_of").asText("");
            if (!job.path("compare_with").asText("").isEmpty()) {
                before = api.sessions.get(job.get("compare_with").asText());
                against = "given";
            } else if (!rerunOf.isEmpty() && api.sessions.get(rerunOf).kind().equals(s.kind())) {
                before = api.sessions.get(rerunOf);
                against = "rerun_of";
                Object[] ref = Baselines.referenceFor(api.sessions, s);
                if ("baseline".equals(ref[1]) && ref[0] != null) {
                    before = (Session) ref[0];
                    against = "baseline";
                }
            } else {
                Object[] ref = reference(s);
                before = (Session) ref[0];
                against = (String) ref[1];
            }
            if (before != null && s.status().equals(Session.COMPLETED)) out.set("diff", compactDiff(Comparison.diff(before, s), before, s, against));
            out.put("is_baseline", Baselines.isBaseline(api.sessions, s));
        }
        Object[] brief = briefFindings(advice, "low", 5);
        out.set("findings", (ArrayNode) brief[0]);
        if ((Integer) brief[1] > 0) out.put("more_findings", (Integer) brief[1]);
        ArrayNode next = nextActions(s, advice);
        ObjectNode more = moreLaunches(out.get("diff"));
        if (more != null) {
            next.insert(0, more);
            while (next.size() > 5) next.remove(next.size() - 1);
        }
        out.set("next_actions", next);
        if (job.has("build")) out.set("build", job.get("build"));
        if (job.has("command")) out.put("equivalent_command", job.get("command").asText());
        return out;
    }

    List<Session> children(Session s) throws IOException {
        List<Session> out = new ArrayList<>();
        for (String c : api.sessions.validIds(s.children())) out.add(api.sessions.get(c));
        return out;
    }

    /** Ready-made calls for what to try next: the findings' next goals and experiments, then the before/after check of a code change. */
    ArrayNode nextActions(Session s, JsonNode advice) throws IOException {
        ArrayNode actions = Json.array();
        Set<String> seen = new LinkedHashSet<>();
        List<String> keys = api.targetsOf(s);
        List<String> allKeys = api.env().targets().stream().map(Target::key).toList();
        String host = s.origin().startsWith("remote:") ? s.origin().substring("remote:".length()) : "";
        java.util.function.BiConsumer<ObjectNode, String[]> add = (act, extra) -> {
            if (!host.isEmpty() && act.get("tool").asText().equals("start_profile")) ((ObjectNode) act.get("arguments")).put("host", host);
            String key = act.get("tool").asText() + " " + AgentJson.sortedJson(act.get("arguments"));
            if (!seen.contains(key) && actions.size() < 5) {
                seen.add(key);
                if (extra != null) act.put(extra[0], extra[1]);
                actions.add(act);
            }
        };
        if (s.status().equals(Session.FAILED)) {
            if (s.kind().equals("run")) add.accept(action("read_output", AgentApi.args("session", s.id(), "tail", 80), "See why the program failed."), null);
            return actions;
        }
        if (s.kind().equals("trace") && !s.config().path("app").asText("").isEmpty() && s.status().equals(Session.COMPLETED)) {
            Map<String, String> depths = Map.of("breakdown", "detailed", "kernels", "detailed", "java", "java");
            for (JsonNode run : advice.path("runs")) {
                for (JsonNode f : run.path("findings")) {
                    String depth = depths.get(f.path("next").path("goal").asText(""));
                    if (!f.path("severity").asText().equals("info") && depth != null && !depth.equals(s.config().path("app_depth").asText(""))) {
                        add.accept(action("record_app", AgentApi.args("app", s.config().get("app").asText(), "depth", depth,
                                "settings", s.config().path("app_values").isObject() ? s.config().get("app_values") : Json.object()),
                                f.path("title").asText() + ": record at depth " + depth + "."), null);
                    }
                }
            }
            add.accept(action("rerun", AgentApi.args("session", s.id()), "After a change to the app, record again: the result has a before/after diff."), null);
            return actions;
        }
        if (!List.of("run", "comparison", "sweep").contains(s.kind()) || !s.status().equals(Session.COMPLETED)) return actions;
        boolean hasSize = Stream.concat(Json.strings(s.config().get("app_args")).stream(), Json.strings(s.config().get("baseline_args")).stream())
                .anyMatch(x -> x.contains("{size}"));
        boolean changesCode = false;
        for (JsonNode run : advice.path("runs")) {
            List<String> runKeys = s.kind().equals("comparison")
                    ? List.of(api.sessions.get(run.path("session").asText()).target().path("key").asText("")) : keys;
            for (JsonNode f : run.path("findings")) {
                if (f.path("severity").asText().equals("info")) continue;
                if (f.path("tasks").size() > 0) changesCode = true;
                String title = f.path("title").asText();
                String why = f.path("next").isObject() ? title + ": " + f.path("next").path("label").asText() : title;
                String nxt = f.path("next").path("goal").asText("");
                String tryKind = f.path("try_it").path("kind").asText("");
                if (tryKind.equals("repetitions")) {
                    add.accept(action("rerun", AgentApi.args("session", s.id(), "changes", AgentApi.args("repeat", 5)), title + ": measure again with 5 repetitions."), null);
                }
                if (tryKind.equals("parameter-sweep") && s.kind().equals("run")) {
                    boolean hasWg = Json.strings(s.config().get("app_args")).stream().anyMatch(x -> x.contains("{wg}"));
                    add.accept(action("start_profile", AgentApi.args("from_session", s.id(), "kind", "sweep", "targets", keys,
                            "sweep", AgentApi.args("param", "wg", "values", "32,64,128,256")), title + ": sweep the work-group size."),
                            hasWg ? null : new String[]{"needs", "args with a {wg} placeholder for the local work size the program passes to "
                                    + "WorkerGrid.setLocalWork (see the code hints of this finding)"});
                } else if (nxt.equals("devices") || tryKind.equals("compare-devices")) {
                    add.accept(action("start_profile", AgentApi.args("from_session", s.id(), "goal", "devices", "kind", "compare", "targets", allKeys),
                            nxt.equals("devices") ? why : title + ": compare all devices."), null);
                } else if (nxt.equals("size") || tryKind.equals("size-sweep")) {
                    List<String> ts = new ArrayList<>(new LinkedHashSet<>(Stream.concat(runKeys.stream(), Stream.of("java")).toList()));
                    ObjectNode act = action("start_profile", AgentApi.args("from_session", s.id(), "goal", "size", "kind", "sweep", "targets", ts,
                            "sweep", AgentApi.args("param", "size", "values", "256..16384x4")), why);
                    add.accept(act, hasSize ? null : new String[]{"needs", "args with a {size} placeholder where the program takes its input size (set args)"});
                } else if (!nxt.isEmpty() && AgentConfigs.goalIds().contains(nxt) && Goals.get(nxt).mode().equals("run") && s.kind().equals("run")) {
                    add.accept(action("start_profile", AgentApi.args("from_session", s.id(), "goal", nxt, "kind", "run"), why), null);
                } else if (!nxt.isEmpty() && AgentConfigs.goalIds().contains(nxt) && s.kind().equals("comparison") && Goals.get(nxt).mode().equals("run")
                        && !runKeys.get(0).isEmpty()) {
                    add.accept(action("start_profile", AgentApi.args("from_session", run.path("session").asText(), "goal", nxt, "kind", "run"), why), null);
                }
            }
        }
        if (changesCode && s.kind().equals("run")) {
            add.accept(action("findings", AgentApi.args("session", s.id(), "finding", topId(advice)), "Details and prompt_context of the top finding, for a code change."), null);
            if (api.buildable(s.project())) {
                add.accept(action("rerun", AgentApi.args("session", s.id(), "build", true), "After changing the code, build and run again: the result has a before/after diff."), null);
            } else {
                add.accept(action("rerun", AgentApi.args("session", s.id()), "After changing the code (and rebuilding), run again: the result has a before/after diff."), null);
            }
        }
        return actions;
    }

    /** When a before/after is not conclusive: measure the new run again with more launches, against the same reference. */
    static ObjectNode moreLaunches(JsonNode d) {
        if (d == null || !d.isObject()) return null;
        JsonNode test = d.path("test");
        int n = 0;
        for (JsonNode x : test.path("n")) {
            if (x.asInt() == 0) return null;  // one of the two runs failed: more launches of the other cannot be compared with it
            n = Math.max(n, x.asInt());
        }
        int repeat;
        String why;
        if (!test.has("p_value")) {  // single launches: even a "significant" change may be noise
            repeat = 3;
            why = "Measured with single launches: run again with 3 to test the change.";
        } else if (!d.path("significant").asBoolean(false) && test.get("p_value").asDouble() < 0.2 && n < 15) {
            return action("rerun", AgentApi.args("session", d.get("after").asText(), "changes", AgentApi.args("repeat", 5, "max_repeat", 15),
                    "compare_with", d.get("before").asText()), "Not conclusive yet (p = " + test.get("p_value").asText()
                    + "): run the current code again, launching until its mean is known within 1% (5 to 15 launches), compared with the same reference.");
        } else {
            return null;
        }
        return action("rerun", AgentApi.args("session", d.get("after").asText(), "changes", AgentApi.args("repeat", repeat), "compare_with", d.get("before").asText()), why);
    }

    /** The baseline or previous run; for a program without a project, the previous completed run of the same program on the same device. */
    Object[] reference(Session s) {
        Object[] ref = Baselines.referenceFor(api.sessions, s);
        if (ref[0] != null || !s.project().isEmpty() || !s.kind().equals("run")) return ref;
        List<String> same = List.of("name", "mode", "main_class", "jar", "java_file", "classpath");
        for (Session o : api.sessions.list()) {  // newest first
            if (!o.id().equals(s.id()) && o.kind().equals("run") && o.status().equals(Session.COMPLETED) && o.project().isEmpty()
                    && o.created().compareTo(s.created()) <= 0 && o.target().path("key").asText("").equals(s.target().path("key").asText(""))
                    && o.name().equals(s.name()) && same.stream().allMatch(k -> o.config().path(k).equals(s.config().path(k)))) {
                return new Object[]{o, "previous"};
            }
        }
        return new Object[]{null, ""};
    }

    static ObjectNode runSummary(Session s) {
        ObjectNode row = Comparison.row(s);
        ObjectNode out = Json.object();
        ObjectNode t = out.putObject("target");
        t.set("key", s.target() == null ? null : s.target().get("key"));
        t.set("label", s.target() == null ? null : s.target().get("label"));
        AgentJson.putNum(out, "wall_time_s", AgentJson.r(s.wallTime(), 4));
        out.put("repetitions", s.wallTimes().size());
        AgentJson.putNum(out, "noise_cv", AgentJson.r(s.wallTimeCv(), 3));
        JsonNode load = s.json().path("environment").path("load");
        if (load.isObject() && load.path("load1").asDouble(0) > 0.5 * load.path("cpus").asDouble(1)) {
            out.putArray("warnings").add("The machine was busy when this was measured (load " + load.get("load1").asText() + " on "
                    + load.path("cpus").asText() + " CPUs): other programs may have disturbed the numbers.");
        }
        JsonNode gpuState = s.json().path("environment").path("gpu");
        if (gpuState.path("before").isArray() && !gpuState.path("before").isEmpty()) {
            JsonNode first = gpuState.path("before").get(0);
            ObjectNode g = out.putObject("gpu");
            for (String k : List.of("pstate", "sm_clock_mhz", "sm_clock_max_mhz", "power_limit_w", "temperature_c")) {
                if (first.has(k) && !first.get(k).isNull()) g.set(k, first.get(k));
            }
            ObjectNode cond = GpuState.condition(s.json().get("environment"));
            if (cond.path("busy_sm_clock_mhz").isNumber()) g.set("busy_sm_clock_mhz", cond.get("busy_sm_clock_mhz"));
            if (!cond.path("held").isEmpty()) {
                g.set("throttled_s", cond.get("held"));
                g.put("note", "Held back while busy (" + GpuState.describe(cond) + "): kernel times depend on the GPU's power and thermal state; "
                        + "compare runs made in the same state.");
            }
        }
        JsonNode pulse = s.summaries() == null ? null : s.summaries().get("tornado-profiler");
        if (pulse != null && pulse.isObject()) {
            JsonNode m = pulse.path("metrics");
            double tg = m.path("task_graph_time").asDouble(0);
            ObjectNode b = out.putObject("breakdown");
            AgentJson.putNum(b, "task_graph_ms", AgentJson.ms(tg));
            b.set("executions", pulse.get("executions"));
            ObjectNode share = b.putObject("share");
            Map<String, String> parts = new LinkedHashMap<>();
            parts.put("kernel", "kernel_time");
            parts.put("copy_in", "copy_in_time");
            parts.put("copy_out", "copy_out_time");
            parts.put("dispatch", "dispatch_time");
            parts.put("compile", "compile_time");
            parts.forEach((k, f) -> {
                double v = m.path(f).asDouble(0);
                if (v != 0 && tg != 0) share.put(k, AgentJson.r(v / tg, 3));
            });
            AgentJson.putNum(b, "first_to_warm", AgentJson.r(AgentJson.num(row, "first_to_warm"), 2));
            AgentJson.putNum(b, "energy_j", AgentJson.r(AgentJson.num(m, "energy_j"), 4));
            ArrayNode kernels = b.putArray("kernels");
            List<JsonNode> ks = new ArrayList<>();
            pulse.path("kernels").forEach(ks::add);
            ks.sort(Comparator.comparingDouble(k -> -k.path("time_ns").asDouble(0)));
            for (JsonNode k : ks.subList(0, Math.min(5, ks.size()))) {
                ObjectNode o = kernels.addObject();
                o.set("task", k.get("name"));
                o.set("method", k.get("method"));
                AgentJson.putNum(o, "time_ms", AgentJson.ms(AgentJson.num(k, "time_ns")));
            }
        } else if (s.summaries() != null && !s.summaries().isEmpty()) {
            List<String> names = new ArrayList<>();
            s.summaries().fieldNames().forEachRemaining(names::add);
            names.sort(null);
            out.set("sources", Json.toArray(names));
        }
        return out;
    }

    /** {ArrayNode brief findings, Integer how many more}. */
    static Object[] briefFindings(JsonNode advice, String minSeverity, int limit) {
        int cutoff = AgentApi.SEVERITY.get(minSeverity);
        List<ObjectNode> items = new ArrayList<>();
        boolean many = advice.path("runs").size() > 1;
        for (JsonNode run : advice.path("runs")) {
            for (JsonNode f : run.path("findings")) {
                if (AgentApi.SEVERITY.getOrDefault(f.path("severity").asText(), 3) > cutoff) continue;
                ObjectNode item = Json.object();
                item.set("id", f.get("id"));
                item.set("severity", f.get("severity"));
                item.set("title", f.get("title"));
                AgentJson.putNum(item, "impact", AgentJson.r(AgentJson.num(f, "impact_share"), 3));
                item.put("fix", AgentJson.clip(f.path("fix").asText(""), 280));
                TreeSet<String> methods = new TreeSet<>();
                f.path("tasks").forEach(t -> { if (!t.path("method").asText("").isEmpty()) methods.add(t.get("method").asText()); });
                item.set("methods", Json.toArray(new ArrayList<>(methods)));
                if (many) {
                    item.set("run", run.get("session"));
                    item.set("target", run.get("target"));
                }
                items.add(item);
            }
        }
        items.sort(Comparator.comparingInt((ObjectNode x) -> AgentApi.SEVERITY.getOrDefault(x.path("severity").asText(), 3))
                .thenComparingDouble(x -> -x.path("impact").asDouble(0)));
        ArrayNode out = Json.array();
        items.stream().limit(limit).forEach(out::add);
        return new Object[]{out, Math.max(0, items.size() - limit)};
    }

    static String topId(JsonNode advice) {
        ArrayNode items = (ArrayNode) briefFindings(advice, "low", 1)[0];
        return items.isEmpty() ? "" : items.get(0).path("id").asText();
    }

    static ObjectNode compactDiff(ObjectNode d, Session before, Session after, String against) {
        JsonNode wall = null;
        for (JsonNode row : d.path("rows")) if (row.path("metric").asText().startsWith("Wall")) { wall = row; break; }
        Double change = wall == null ? null : AgentJson.num(wall, "change");
        ObjectNode test = AgentStats.compareTimes(before.wallTimes(), after.wallTimes(), 0.03, 0.05);
        Boolean significant = test.get("significant").isNull() ? null : test.get("significant").asBoolean();
        if (significant == null && change != null) {  // single launches: the advisor's rule of thumb
            double noise = Math.max(Objects.requireNonNullElse(before.wallTimeCv(), 0.0), Objects.requireNonNullElse(after.wallTimeCv(), 0.0));
            significant = Math.abs(change) >= 0.03 && (noise == 0 || Math.abs(change) >= 2 * noise);
            test.put("method", "threshold (change of 3% and twice the noise); repeat >= 3 for a test");
        }
        ObjectNode out = Json.object();
        out.put("before", before.id()).put("after", after.id()).put("against", against);
        out.set("summary", d.get("summary"));
        AgentJson.putNum(out, "wall_change", AgentJson.r(change, 4));
        if (significant == null) out.putNull("significant"); else out.put("significant", significant);
        out.set("test", test);
        ArrayNode metrics = out.putArray("metrics");
        for (JsonNode row : d.path("rows")) {
            ObjectNode m = metrics.addObject();
            m.set("metric", row.get("metric"));
            m.set("unit", row.get("unit"));
            AgentJson.putNum(m, "before", AgentJson.r(AgentJson.num(row, "before"), 4));
            AgentJson.putNum(m, "after", AgentJson.r(AgentJson.num(row, "after"), 4));
            AgentJson.putNum(m, "change", AgentJson.r(AgentJson.num(row, "change"), 4));
            m.set("verdict", row.get("verdict"));
        }
        ArrayNode tasks = out.putArray("tasks");
        for (JsonNode t : d.path("tasks")) {
            if (tasks.size() >= 10) break;
            ObjectNode o = tasks.addObject();
            o.set("task", t.get("task"));
            AgentJson.putNum(o, "change", AgentJson.r(AgentJson.num(t, "change"), 4));
        }
        return out;
    }

    /** A sweep value's sessions (for findings and diff) and kernel times per target: with a run goal such as kernels, each value is a full profile. */
    static void sweepPoint(ObjectNode row, List<Session> children, String value) {
        ObjectNode sessionsOut = row.putObject("sessions"), kernel = Json.object();
        for (Session c : children) {
            if (!c.config().path("sweep_value").asText("").equals(value)) continue;
            String key = c.target() == null ? "" : c.target().path("key").asText("");
            sessionsOut.put(key, c.id());
            JsonNode k = c.summaries().path("tornado-profiler").path("metrics").path("kernel_time");
            if (k.isNumber() && k.asDouble() != 0) AgentJson.putNum(kernel, key, AgentJson.ms(k.asDouble()));
        }
        if (!kernel.isEmpty()) row.set("kernel_ms", kernel);
    }
}
