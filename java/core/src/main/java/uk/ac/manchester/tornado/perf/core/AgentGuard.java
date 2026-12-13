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

/** Who runs what in the agent API: the owner and liveness of a session, and one measurement at a time. */
final class AgentGuard {
    final AgentApi api;

    AgentGuard(AgentApi api) {
        this.api = api;
    }

    void writeOwner(String sid) {
        try {
            ObjectNode o = Json.object();
            o.put("pid", ProcessHandle.current().pid()).put("host", MeasureLock.host());
            Files.writeString(api.sessions.path(sid).resolve(AgentApi.OWNER_FILE), Json.compact(o));
        } catch (IOException ignored) {
            Log.swallowed(ignored);
            // only for other processes' status reports
        }
    }

    ObjectNode owner(String sid) {
        try {
            JsonNode n = Json.read(api.sessions.path(sid).resolve(AgentApi.OWNER_FILE));
            return n instanceof ObjectNode o && o.path("pid").isIntegralNumber() ? o : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** here: this process runs it; elsewhere: another process does; dead: left running by a process that has ended; finished. */
    String liveness(Session s) {
        if (api.runner.handles.containsKey(s.id())) return "here";
        if (!s.status().equals(Session.RUNNING) && !s.status().equals(Session.PENDING)) return "finished";
        ObjectNode owner = owner(s.id());
        if (owner != null && owner.path("host").asText().equals(MeasureLock.host())) {
            long pid = owner.get("pid").asLong();
            if (pid == ProcessHandle.current().pid()) return "dead";  // ours, but no longer in the runner
            return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) ? "elsewhere" : "dead";
        }
        MeasureLock ml = new MeasureLock(api.sessions.root(), s.target() == null ? "" : s.target().path("key").asText(""));
        if (ml.holder().path("session").asText("").equals(s.id()) && ml.busy() != null) return "elsewhere";  // it holds the lock now
        // Started by the desktop app or the command line: each launch ends within its time limit, and every launch writes
        // files in the session folder when it starts; longer than one run's launches since the last write: the process has gone.
        JsonNode cfg = s.config() == null ? Json.object() : s.config();
        int launches = Math.max(1, cfg.path("repetitions").asInt(1)) + cfg.path("warmup_runs").asInt(0) + Math.max(1, s.tools().size());
        double bound = cfg.path("timeout_s").asDouble(3600) * launches + 120;
        return (System.currentTimeMillis() - lastActivity(s.id())) / 1000.0 < bound ? "elsewhere" : "dead";
    }

    long lastActivity(String sid) {
        try (Stream<Path> walk = Files.walk(api.sessions.path(sid))) {
            return walk.mapToLong(p -> {
                try {
                    return Files.getLastModifiedTime(p).toMillis();
                } catch (IOException e) {
                    return 0;
                }
            }).max().orElse(0);
        } catch (IOException | UncheckedIOException e) {
            return 0;
        }
    }

    /** For recordings of apps and attaches: "" (the host lock) and every device of this machine, which the app may use. */
    List<String> allDevices() {
        List<String> out = new ArrayList<>(List.of(""));
        for (Target x : api.env().targets()) out.add(x.key());
        return out;
    }

    /** One measurement at a time on this machine: this server's profiles, and the measurement lock every process takes. */
    void checkBusy() {
        checkBusy(null);
    }

    /**
     * With per-device locks (TORNADO_PERF_LOCK_SCOPE=device), only the devices it will use ({@code devices}; "" for
     * recordings and attaches; null: a build, which then does not wait).
     */
    void checkBusy(List<String> devices) {
        boolean perDevice = MeasureLock.lockScope().equals("device");
        if (perDevice && devices == null) return;
        java.util.Set<String> wanted = new java.util.HashSet<>();
        if (perDevice) for (String d : devices) wanted.add(new MeasureLock(api.sessions.root(), d).device);
        List<String> running = new ArrayList<>();
        for (String sid : api.runner.handles.keySet()) {
            try {
                Session other = api.sessions.get(sid);
                if (!other.parent().isEmpty()) continue;
                if (perDevice && !wanted.contains(new MeasureLock(api.sessions.root(), other.target() == null ? "" : other.target().path("key").asText("")).device)) continue;
                running.add(sid);
            } catch (IOException e) {
                running.add(sid);
            }
        }
        if (running.isEmpty()) {
            for (String d : perDevice ? devices : List.of("")) {
                ObjectNode holder = new MeasureLock(api.sessions.root(), d).busy();
                if (holder != null) {
                    running.add(holder.path("session").asText("").isEmpty() ? "?" : holder.get("session").asText());
                    break;
                }
            }
        }
        if (!running.isEmpty()) {
            String who = running.get(0);
            AgentError e = new AgentError("busy", "Another profile is measuring on this machine (" + who
                    + "); measurements running at the same time disturb each other.").valid(running);
            if (!who.equals("?")) e.fix("job_status", AgentApi.args("session", who, "wait_s", 30));
            throw e;
        }
    }

    void checkReusable(Session s, boolean rerun) {
        if (!s.origin().isEmpty()) {
            throw new AgentError("untrusted-session", s.id() + " was recorded elsewhere (" + s.origin() + "); the agent API does not run other people's commands.")
                    .hint("A person can re-run it with `tornado-perf rerun --trust`.");
        }
        if (!api.policy.allowRerun) throw new AgentError("policy-denied", "This server does not re-run api.sessions.");
        boolean appTrace = rerun && s.kind().equals("trace") && !s.config().path("app").asText("").isEmpty() && s.config().path("argv").size() > 0;
        if (!appTrace && (!List.of("run", "comparison", "sweep").contains(s.kind()) || !AgentApi.CODE_MODES.contains(s.config().path("mode").asText("classpath")))) {
            String mode = s.config().path("mode").asText("");
            throw new AgentError("policy-denied", s.id() + " is a " + s.kind() + " (" + (mode.isEmpty() ? "no program" : mode)
                    + "); the agent API re-runs Java programs it launched (run, compare, sweep), not traces or commands.");
        }
        String where = liveness(s);
        if (where.equals("here") || where.equals("elsewhere")) throw new AgentError("not-finished", s.id() + " is still running.").fix("job_status", AgentApi.args("session", s.id()));
    }

    void requireFinished(Session s) {
        String where = liveness(s);
        if (where.equals("here") || where.equals("elsewhere")) {
            throw new AgentError("not-finished", s.id() + " is still running.").fix("job_status", AgentApi.args("session", s.id(), "wait_s", 30));
        }
    }
}
