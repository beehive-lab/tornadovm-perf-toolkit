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

/** The agent API's remote hosts: the allow-list check, calls of the remote tornado-perf, and profiles that run there. */
final class AgentRemoteTools {
    final AgentApi api;

    AgentRemoteTools(AgentApi api) {
        this.api = api;
    }

    void checkHost(String host) {
        if (!api.policy.remoteHosts.contains(host)) {
            throw new AgentError("policy-denied", "This server does not run on " + PyFormat.repr(host) + ".")
                    .hint("A person can allow a host with --allow-host HOST (ssh destination).").valid(api.policy.remoteHosts);
        }
    }

    JsonNode remoteCall(String host, List<String> args) {
        checkHost(host);
        try {
            return Remote.runRemote(host, args, remoteCommand(), Duration.ofSeconds(120));
        } catch (IllegalArgumentException | UncheckedIOException e) {
            throw new AgentError("cannot-run", String.valueOf(e.getMessage()));
        }
    }

    String remoteCommand() {
        return api.settings.remoteCommand == null || api.settings.remoteCommand.isEmpty() ? "tornado-perf" : api.settings.remoteCommand;
    }

    ObjectNode startRemote(ObjectNode a, AgentApi.Progress progress, BooleanSupplier cancelled) throws IOException {
        String host = a.get("host").asText();
        checkHost(host);
        if (AgentJson.truthy(a.get("app")) || a.path("build").asBoolean(false) || AgentJson.truthy(a.get("jvm_options"))) {
            throw new AgentError("policy-denied", "On a remote host the agent API runs projects registered there and sessions recorded there, "
                    + "without programs given by path, builds or JVM options.").hint("See projects with host=" + PyFormat.repr(host) + ".");
        }
        ObjectNode cfg;
        List<String> keys;
        if (AgentJson.truthy(a.get("project"))) {
            if (a.has("args") && !a.get("args").isNull()) throw new AgentError("invalid-argument", "A project runs with its own arguments.");
            cfg = Json.object();
            cfg.put("project", a.get("project").asText());
            keys = Json.strings(a.get("targets"));
        } else if (AgentJson.truthy(a.get("from_session"))) {
            Session old = api.session(a.get("from_session").asText());
            if (!old.origin().equals("remote:" + host)) {
                throw new AgentError("untrusted-session", old.id() + " was not recorded on " + host + ".").hint("Re-run a session on the host it was recorded on.");
            }
            cfg = old.config().deepCopy();
            cfg.remove("sweep");
            if (a.has("args")) cfg.set("app_args", a.get("args"));
            if (a.has("baseline_args")) cfg.set("baseline_args", a.get("baseline_args"));
            keys = a.has("targets") && !a.get("targets").isEmpty() ? Json.strings(a.get("targets")) : api.targetsOf(old);
        } else {
            throw new AgentError("app-missing", "Give project (registered on the host) or from_session.");
        }
        if (keys.isEmpty()) throw new AgentError("invalid-argument", "Give targets (device keys on the host).").fix("environment", AgentApi.args("host", host));
        if (a.has("tasks")) cfg.set("device_tasks", a.get("tasks"));
        cfg.put("repetitions", a.has("repeat") ? a.get("repeat").asInt() : cfg.path("repetitions").asInt(0) > 0 ? cfg.get("repetitions").asInt() : 3);
        if (a.has("warmup")) cfg.put("warmup_runs", a.get("warmup").asInt());
        String goal = a.path("goal").asText("");
        if (!goal.isEmpty() && !AgentConfigs.goalIds().contains(goal)) throw new AgentError("unknown-goal", "No goal " + PyFormat.repr(goal) + ".").valid(new ArrayList<>(new TreeSet<>(AgentConfigs.goalIds())));
        String kind = a.path("kind").asText("");
        if (kind.isEmpty()) kind = !goal.isEmpty() ? Goals.get(goal).mode() : keys.size() == 1 ? "run" : "compare";
        ObjectNode sweep = null;
        int values = 1;
        if (kind.equals("sweep")) {
            JsonNode sw = a.path("sweep");
            if (!AgentJson.truthy(sw.get("values"))) throw new AgentError("invalid-argument", "kind sweep needs sweep.values.");
            List<String> vals = sw.get("values").isTextual() ? Sweeps.parseValues(sw.get("values").asText()) : Json.strings(sw.get("values"));
            values = vals.size();
            sweep = Json.object();
            sweep.put("parameter", sw.path("param").asText("").isEmpty() ? "size" : sw.get("param").asText()).put("values", String.join(",", vals))
                    .put("where", sw.path("where").asText("arg")).put("template", sw.path("template").asText(""));
        }
        int perRun = cfg.path("repetitions").asInt(1) + cfg.path("warmup_runs").asInt(0);
        int total = perRun * keys.size() * values;
        api.policy.checkLaunches(total);
        List<String> cliArgs = Commands.codeArgs(kind, cfg, keys, goal, a.has("tools") ? Json.strings(a.get("tools")) : null, sweep);
        String command = Commands.commandLine(cliArgs, host, Command.IS_WINDOWS);
        if (a.path("dry_run").asBoolean(false)) {
            ObjectNode out = Json.object();
            out.put("dry_run", true).put("host", host).put("kind", kind);
            out.set("targets", Json.toArray(keys));
            out.put("launches", total).put("equivalent_command", command);
            return out;
        }
        List<String> busy = api.remoteJobs.values().stream().filter(j -> j.running() && j.host.equals(host)).map(j -> j.id).toList();
        if (!busy.isEmpty()) throw new AgentError("busy", "A profile is already running on " + host + ".").valid(busy);
        AgentRemote job = new AgentRemote(host, cliArgs, remoteCommand(), api.sessions, total).start();
        api.remoteJobs.put(job.id, job);
        api.jobs.put(job.id, AgentConfigs.job(total, command));
        return remoteView(job.id, a.get("wait_s"), progress, cancelled);
    }

    ObjectNode remoteView(String jid, JsonNode waitS, AgentApi.Progress progress, BooleanSupplier cancelled) throws IOException {
        AgentRemote job = api.remoteJobs.get(jid);
        double wait = Math.min(waitS == null || waitS.isNull() ? AgentApi.DEFAULT_WAIT_S : waitS.asDouble(), api.policy.maxWaitS);
        long deadline = System.currentTimeMillis() + (long) (wait * 1000);
        while (job.running() && !cancelled.getAsBoolean()) {
            if (System.currentTimeMillis() >= deadline && !api.waitForever) break;
            if (progress != null) progress.report(0, null, "running on " + job.host);
            AgentApi.sleep(500);
        }
        if (job.running()) {
            ObjectNode out = Json.object();
            out.put("session", jid).put("status", Session.RUNNING).put("host", job.host)
                    .put("elapsed_s", Math.round((System.currentTimeMillis() - job.started) / 100.0) / 10.0)
                    .put("note", "Running on " + job.host + "; the session is copied here when it ends.");
            ArrayNode next = out.putArray("next_actions");
            next.add(AgentResults.action("job_status", AgentApi.args("session", jid, "wait_s", 60), "Wait for the result."));
            next.add(AgentResults.action("cancel", AgentApi.args("session", jid), "Stop waiting."));
            return out;
        }
        if (job.error != null) throw job.error;
        ObjectNode out = api.results.result(job.session);
        ObjectNode remote = out.putObject("remote");
        remote.put("host", job.host).put("job", jid);
        JsonNode rid = job.remote.path("session").path("id");
        if (rid.isMissingNode()) remote.putNull("session"); else remote.set("session", rid);
        out.put("equivalent_command", api.jobs.getOrDefault(jid, Json.object()).path("command").asText(""));
        return out;
    }
}
