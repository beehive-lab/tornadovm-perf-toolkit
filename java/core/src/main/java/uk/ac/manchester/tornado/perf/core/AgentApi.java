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

/**
 * The agent API: the operations an AI agent uses to profile, read findings and verify changes. One entry point,
 * {@link #call}: tool name + JSON arguments -> JSON result. The MCP server and {@code tornado-perf agent call} are thin
 * transports over it; the tool definitions are the resource tornado-perf/agent/tools.json. This class holds the tools;
 * the rest is beside it: {@link AgentResults} (waiting, results, next actions), {@link AgentGuard} (owners, liveness, one
 * measurement at a time), {@link AgentRemoteTools} (remote hosts), {@link AgentConfigs} (run configurations) and
 * {@link AgentJson} (schema checks, size limits).
 */
public final class AgentApi {
    public static final int AGENT_API_VERSION = 1;
    static final double DEFAULT_WAIT_S = 20.0;
    static final int DEFAULT_REPEAT = 3;
    static final String OWNER_FILE = "agent-owner.json";
    static final List<String> CODE_MODES = List.of("classpath", "jar", "file", "module");
    static final Map<String, Integer> SEVERITY = Map.of("high", 0, "medium", 1, "low", 2, "info", 3);

    /** Progress of a call that waits: launches (or runs) done, the total if known, what happens now. */
    public interface Progress {
        void report(double done, Integer total, String message);
    }

    public final Settings settings;
    public final AgentPolicy policy;
    public final SessionStore sessions;
    public final Projects projects;
    public final Runner runner;
    /** One-shot command line: the process ends with the call, so its own runs are waited for. */
    final boolean waitForever;
    final Map<String, ObjectNode> jobs = new ConcurrentHashMap<>();
    final Map<String, AgentRemote> remoteJobs = new ConcurrentHashMap<>();
    final Object lock = new Object();
    volatile Environment env;
    final Map<String, ObjectNode> defs = new LinkedHashMap<>();
    final AgentResults results = new AgentResults(this);
    final AgentGuard guard = new AgentGuard(this);
    final AgentRemoteTools remote = new AgentRemoteTools(this);

    public AgentApi(Settings settings, AgentPolicy policy, boolean waitForever) {
        this.settings = settings;
        this.policy = policy;
        this.sessions = new SessionStore(settings.sessionsPath());
        this.projects = new Projects(settings.projectsPath());
        this.runner = new Runner(sessions);
        this.waitForever = waitForever;
        for (JsonNode d : toolDefinitions()) defs.put(d.get("name").asText(), (ObjectNode) d);
    }

    /** The tool definitions (the resource tornado-perf/agent/tools.json). */
    public static ArrayNode toolDefinitions() {
        try (InputStream in = AgentApi.class.getResourceAsStream("/tornado-perf/agent/tools.json")) {
            if (in == null) throw new IllegalStateException("tools.json is missing from the build");
            return (ArrayNode) Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8)).get("tools");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // -- entry point ------------------------------------------------------------------------------

    /** Run one tool. Throws {@link AgentError}; any other exception is reported as cannot-run or invalid-argument. */
    public ObjectNode call(String name, JsonNode arguments, Progress progress, BooleanSupplier cancelled) {
        if (!defs.containsKey(name)) throw new AgentError("unknown-tool", "No tool " + PyFormat.repr(name) + ".").valid(new ArrayList<>(new TreeSet<>(defs.keySet())));
        ObjectNode a = arguments != null && arguments.isObject() ? ((ObjectNode) arguments).deepCopy() : Json.object();
        AgentJson.validate(a, defs.get(name).get("inputSchema"), name);
        BooleanSupplier stop = cancelled == null ? () -> false : cancelled;
        ObjectNode result;
        try {
            result = switch (name) {
                case "environment" -> environment(a);
                case "goals" -> goals(a);
                case "projects" -> projectsTool(a);
                case "apps" -> apps();
                case "record_app" -> recordApp(a, progress, stop);
                case "jvms" -> jvms();
                case "attach" -> attach(a, progress, stop);
                case "start_profile" -> startProfile(a, progress, stop);
                case "job_status" -> jobStatus(a, progress, stop);
                case "cancel" -> cancel(a);
                case "findings" -> findings(a);
                case "rerun" -> rerun(a, progress, stop);
                case "diff" -> diffTool(a);
                case "sessions" -> sessionsTool(a);
                case "baseline" -> baseline(a);
                case "read_output" -> readOutput(a);
                default -> throw new AgentError("unknown-tool", "No tool " + PyFormat.repr(name) + ".");
            };
        } catch (AgentError e) {
            throw e;
        } catch (IllegalArgumentException | IOException | UncheckedIOException e) {  // the toolkit's own errors are worded for people
            String msg = e instanceof NoSuchFileException n ? "File not found: " + n.getFile() : String.valueOf(e.getMessage());
            throw new AgentError(name.equals("start_profile") || name.equals("rerun") ? "cannot-run" : "invalid-argument", msg);
        }
        ObjectNode out = Json.object();
        out.put("agent_api", AGENT_API_VERSION);
        out.setAll(result);
        return out;
    }

    /** Stop every running profile (and its program); called when the client goes away. */
    public void shutdown(long timeoutMs) {
        remoteJobs.values().forEach(j -> { if (j.running()) j.cancel(); });
        List<Runner.Handle> hs = new ArrayList<>(runner.handles.values());
        hs.forEach(Runner.Handle::cancel);
        long deadline = System.currentTimeMillis() + timeoutMs;  // the runner drops a handle once its session is saved
        while (System.currentTimeMillis() < deadline && hs.stream().anyMatch(h -> runner.handles.containsKey(h.sessionId))) sleep(50);
    }

    Environment env() {
        if (env == null) env = Environment.discover(settings);
        return env;
    }

    // -- tools: the machine ----------------------------------------------------------------------------

    ObjectNode environment(ObjectNode a) {
        ObjectNode out = Json.object();
        if (!a.path("host").asText("").isEmpty()) {
            String host = a.get("host").asText();
            JsonNode e = remote.remoteCall(host, List.of("system")).path("environment");
            out.put("host", host);
            ObjectNode t = out.putObject("tornado");
            for (String k : List.of("found", "version", "errors")) t.set(k, e.path("tornado").path(k));
            ArrayNode targets = out.putArray("targets");
            for (JsonNode x : e.path("targets")) {
                ObjectNode o = targets.addObject();
                o.set("key", x.path("key"));
                o.set("label", x.path("label"));
                o.set("type", x.path("device_type"));
                o.set("backend", x.path("backend"));
            }
            Set<String> installed = new TreeSet<>(), missing = new TreeSet<>();
            e.path("tools").fields().forEachRemaining(f -> (f.getValue().path("installed").asBoolean() ? installed : missing).add(f.getKey()));
            ObjectNode tools = out.putObject("tools");
            tools.set("installed", Json.toArray(new ArrayList<>(installed)));
            tools.set("missing", Json.toArray(new ArrayList<>(missing)));
            return out;
        }
        if (a.path("refresh").asBoolean(false)) env = null;
        Environment e = env();
        ObjectNode t = out.putObject("tornado");
        t.put("found", e.tornado.found).put("version", e.tornado.version);
        t.set("errors", Json.toArray(e.tornado.errors));
        ObjectNode j = out.putObject("jdk");
        j.put("found", e.jdk.found()).put("version", (e.jdk.vendor() + " " + e.jdk.version()).strip());
        out.put("os", e.hardware.os() + " " + e.hardware.arch());
        ArrayNode targets = out.putArray("targets");
        for (Target x : e.targets()) {
            ObjectNode o = targets.addObject();
            o.put("key", x.key()).put("label", x.label()).put("type", x.deviceType).put("backend", x.backend);
            if (x.isDefault) o.put("default", true);
        }
        List<String> ids = new ArrayList<>(new TreeSet<>(e.tools.keySet()));
        ObjectNode tools = out.putObject("tools");
        tools.set("installed", Json.toArray(ids.stream().filter(i -> e.tools.get(i).installed).toList()));
        tools.set("missing", Json.toArray(ids.stream().filter(i -> !e.tools.get(i).installed).toList()));
        out.set("limits", policy.describe());
        return out;
    }

    ObjectNode goals(ObjectNode a) {
        String kind = a.path("kind").asText("code");
        ArrayNode list = Json.array();
        for (Goals.Goal g : Goals.GOALS) {
            if (!g.targets().contains(kind)) continue;
            ObjectNode avail = Goals.availability(g.id(), env());
            ObjectNode item = list.addObject();
            item.put("id", g.id()).put("question", g.question()).put("kind", g.mode()).put("available", avail.path("available").asBoolean(true));
            if (!avail.path("note").asText("").isEmpty()) item.put("note", avail.get("note").asText());
            if (!g.id().equals("custom")) {
                List<String> records = kind.equals("code") ? Goals.tools(g.id(), kind, env(), env().targets(), null)
                        : kind.equals("app") ? g.app() : g.jvm();
                item.set("records", Json.toArray(records));
            }
        }
        ObjectNode out = Json.object();
        out.set("goals", list);
        out.put("hint", "start_profile with goal=<id> and kind=<kind>.");
        return out;
    }

    ObjectNode projectsTool(ObjectNode a) {
        String host = a.path("host").asText("");
        List<JsonNode> rows = new ArrayList<>();
        if (!host.isEmpty()) remote.remoteCall(host, List.of("project", "list")).path("projects").forEach(rows::add);
        else rows.addAll(projects.list());
        ArrayNode list = Json.array();
        for (JsonNode p : rows) {
            JsonNode cfg = p.path("config");
            ObjectNode o = list.addObject();
            o.set("id", p.path("id"));
            o.set("name", p.path("name"));
            o.set("source", p.path("source"));
            o.set("folder", p.path("folder"));
            o.put("main_class", cfg.path("main_class").asText("")).put("jar", cfg.path("jar").asText(""));
            o.set("args", Json.toArray(Json.strings(cfg.get("app_args"))));
            o.set("known_tasks", Json.toArray(Json.strings(p.get("known_tasks"))));
            String source = p.path("source").asText("");
            o.put("buildable", source.equals("maven") || source.equals("gradle"));
        }
        ObjectNode out = Json.object();
        out.set("projects", list);
        out.put("allowed", policy.allowProjects);
        if (!host.isEmpty()) out.put("host", host);
        return out;
    }

    ObjectNode apps() throws IOException {
        ArrayNode list = Json.array();
        for (Apps.Recipe r : Apps.loadRecipes(sessions.root()).values()) {
            Map<String, String> values = Apps.resolve(r, null);
            ObjectNode o = list.addObject();
            o.put("id", r.id()).put("name", r.name()).put("description", r.data().path("description").asText(""));
            ArrayNode depths = o.putArray("depths");
            r.depths().fields().forEachRemaining(d -> depths.addObject().put("id", d.getKey())
                    .put("name", d.getValue().path("name").asText("")).put("description", d.getValue().path("description").asText("")));
            ArrayNode settingsOut = o.putArray("settings");
            for (JsonNode x : r.settings()) {
                ObjectNode s = settingsOut.addObject();
                String id = x.path("id").asText(), kind = x.path("kind").asText("text");
                s.put("id", id).put("label", x.path("label").asText("")).put("kind", kind).put("value", values.getOrDefault(id, ""));
                if (kind.equals("file")) s.set("choices", Json.toArray(Apps.choices(x).stream().limit(20).toList()));
            }
            o.set("problems", Json.toArray(Apps.check(r, values)));
        }
        ObjectNode out = Json.object();
        out.set("apps", list);
        out.put("allowed", policy.allowApps);
        out.put("hint", "record_app with app=<id>; settings of kind folder/file take the values found here, a listed choice, "
                + "or a path in the folders this server may run programs from.");
        return out;
    }

    ObjectNode recordApp(ObjectNode a, Progress progress, BooleanSupplier cancelled) throws IOException {
        if (!policy.allowApps) throw new AgentError("policy-denied", "This server does not record apps.");
        Map<String, Apps.Recipe> recipes = Apps.loadRecipes(sessions.root());
        String appId = a.get("app").asText();
        if (!recipes.containsKey(appId)) throw new AgentError("invalid-argument", "No app " + PyFormat.repr(appId) + ".").valid(new ArrayList<>(new TreeSet<>(recipes.keySet())));
        Apps.Recipe recipe = recipes.get(appId);
        String depth = a.path("depth").asText("overview");
        if (!recipe.depths().has(depth)) {
            List<String> depths = new ArrayList<>();
            recipe.depths().fieldNames().forEachRemaining(depths::add);
            throw new AgentError("invalid-argument", recipe.name() + " has no depth " + PyFormat.repr(depth) + ".").valid(depths);
        }
        Map<String, JsonNode> kinds = new LinkedHashMap<>();
        for (JsonNode x : recipe.settings()) kinds.put(x.path("id").asText(), x);
        ObjectNode values = Json.object();
        var it = a.path("settings").fields();
        while (it.hasNext()) {
            var e = it.next();
            if (!kinds.containsKey(e.getKey())) {
                throw new AgentError("invalid-argument", recipe.name() + " has no setting " + PyFormat.repr(e.getKey()) + ".")
                        .valid(new ArrayList<>(new TreeSet<>(kinds.keySet())));
            }
            JsonNode setting = kinds.get(e.getKey());
            String value = e.getValue().isTextual() ? e.getValue().asText() : e.getValue().toString();
            String kind = setting.path("kind").asText("text");
            if ((kind.equals("file") || kind.equals("folder")) && !value.equals(Apps.defaultValue(setting)) && !Apps.choices(setting).contains(value)) {
                policy.checkPath(value, null);  // a folder can hold the app's launcher: only paths the person allowed
            }
            values.put(e.getKey(), value);
        }
        ObjectNode cfg;
        try {
            cfg = Apps.traceConfig(recipe, depth, values, env(), a.path("name").asText(""), System.getenv());
        } catch (IllegalArgumentException e) {
            throw new AgentError("cannot-run", e.getMessage()).hint("See the apps tool for the settings and what was found.");
        }
        double timeout = Math.min(cfg.path("timeout_s").asDouble(policy.maxRunSeconds), policy.maxRunSeconds);
        cfg.put("timeout_s", timeout);
        if (a.path("dry_run").asBoolean(false)) {
            ObjectNode out = Json.object();
            out.put("dry_run", true).put("app", recipe.id()).put("depth", depth);
            out.set("argv", cfg.get("argv"));
            out.set("sources", cfg.get("sources"));
            out.set("settings", cfg.get("app_values"));
            out.put("time_limit_s", timeout);
            return out;
        }
        Session s;
        synchronized (lock) {
            guard.checkBusy(guard.allDevices());
            s = Trace.start(runner, env(), Trace.Config.fromJson(cfg), false);
            jobs.put(s.id(), AgentConfigs.job(1, null));
            guard.writeOwner(s.id());
        }
        return results.waitView(s.id(), a.get("wait_s"), progress, cancelled, 5);
    }

    ObjectNode jvms() {
        List<Attach.Jvm> procs;
        try {
            procs = Attach.listJvms(env());
        } catch (IllegalArgumentException e) {
            throw new AgentError("cannot-run", e.getMessage());
        }
        long own = ProcessHandle.current().pid();
        ArrayNode list = Json.array();
        for (Attach.Jvm p : procs) {
            if (p.pid() != own) list.addObject().put("pid", p.pid()).put("main", p.main()).put("tornado", p.tornado());
        }
        ObjectNode out = Json.object();
        out.set("jvms", list);
        out.put("allowed", policy.allowAttach);
        out.put("hint", "attach with pid=<pid> records it with JFR for duration_s seconds.");
        return out;
    }

    ObjectNode attach(ObjectNode a, Progress progress, BooleanSupplier cancelled) throws IOException {
        if (!policy.allowAttach) throw new AgentError("policy-denied", "This server does not attach to running JVMs.");
        Map<Long, Attach.Jvm> procs = new java.util.TreeMap<>();
        try {
            for (Attach.Jvm p : Attach.listJvms(env())) if (p.pid() != ProcessHandle.current().pid()) procs.put(p.pid(), p);
        } catch (IllegalArgumentException e) {
            throw new AgentError("cannot-run", e.getMessage());
        }
        long pid = a.get("pid").asLong();
        if (!procs.containsKey(pid)) {
            throw new AgentError("invalid-argument", "No JVM with pid " + pid + " of this user (see the jvms tool).")
                    .valid(procs.keySet().stream().map(String::valueOf).toList());
        }
        List<String> tools = Goals.tools(a.path("goal").asText("quick"), "jvm", env(), null, null);
        List<String> refused = policy.attachAgents ? List.of() : tools.stream().filter(t -> !t.equals("jfr")).toList();
        List<String> used = tools.stream().filter(t -> !refused.contains(t)).toList();
        if (used.isEmpty()) throw new AgentError("cannot-run", "JFR is not available here (it needs a JDK).");
        double duration = Math.min(a.path("duration_s").asDouble(30), policy.maxRunSeconds);
        Session s;
        synchronized (lock) {
            guard.checkBusy(guard.allDevices());
            s = Attach.start(runner, env(), pid, procs.get(pid).main(), used, duration, a.path("name").asText(""), false);
            jobs.put(s.id(), AgentConfigs.job(1, null));
            guard.writeOwner(s.id());
        }
        JsonNode waitS = a.has("wait_s") ? a.get("wait_s") : Json.MAPPER.getNodeFactory().numberNode(Math.max(DEFAULT_WAIT_S, duration + 10));
        ObjectNode result = results.waitView(s.id(), waitS, progress, cancelled, 5);
        if (!refused.isEmpty()) {
            String note = "Not recorded: " + String.join(", ", refused) + " (it loads an agent into the JVM; the server allows it with "
                    + "attach_agents in its policy).";
            result.put("note", result.has("note") ? result.get("note").asText() + " " + note : note);
        }
        return result;
    }

    // -- tools: running ---------------------------------------------------------------------------------

    ObjectNode startProfile(ObjectNode a, Progress progress, BooleanSupplier cancelled) throws IOException {
        if (!a.path("host").asText("").isEmpty()) return remote.startRemote(a, progress, cancelled);
        Environment e = env();
        long sources = Stream.of("project", "app", "from_session").filter(k -> AgentJson.truthy(a.get(k))).count();
        if (sources != 1) {
            throw new AgentError("app-missing", "Give exactly one of project, app or from_session.")
                    .hint("See the projects tool, or an earlier session id from sessions.");
        }
        List<String> defaultTargets = new ArrayList<>();
        RunConfig cfg;
        if (AgentJson.truthy(a.get("project"))) {
            if (!policy.allowProjects) throw new AgentError("policy-denied", "This server does not run projects.");
            cfg = AgentConfigs.projectConfig(project(a.get("project").asText()));
        } else if (AgentJson.truthy(a.get("from_session"))) {
            Session old = session(a.get("from_session").asText());
            guard.checkReusable(old, false);
            cfg = RunConfig.fromJson(old.config());
            defaultTargets = targetsOf(old);
        } else {
            policy.checkApp(a.get("app"));
            cfg = AgentConfigs.appConfig(a.get("app"));
        }
        if (!a.path("name").asText("").isEmpty()) cfg.name = a.get("name").asText();
        else if (List.of("", "run", "cli").contains(cfg.name)) cfg.name = "agent";
        if (a.has("args")) cfg.appArgs = new ArrayList<>(Json.strings(a.get("args")));
        if (a.has("baseline_args")) cfg.baselineArgs = new ArrayList<>(Json.strings(a.get("baseline_args")));
        if (a.has("tasks")) cfg.deviceTasks = new ArrayList<>(Json.strings(a.get("tasks")));
        if (a.has("jvm_options")) {
            policy.checkJvmOptions(Json.strings(a.get("jvm_options")));
            cfg.jvmOptions.addAll(Json.strings(a.get("jvm_options")));
        }
        if (a.has("repeat")) cfg.repetitions = a.get("repeat").asInt();
        if (a.has("max_repeat")) cfg.maxRepetitions = a.get("max_repeat").asInt();
        if (a.has("warmup")) cfg.warmupRuns = a.get("warmup").asInt();
        if (a.has("tool_options")) {
            ObjectNode merged = cfg.toolOptions == null ? Json.object() : cfg.toolOptions.deepCopy();
            if (a.get("tool_options").isObject()) merged.setAll((ObjectNode) a.get("tool_options"));
            cfg.toolOptions = AgentConfigs.toolOptions(merged);
        }
        cfg.timeoutS = Math.min(cfg.timeoutS > 0 ? cfg.timeoutS : policy.maxRunSeconds, policy.maxRunSeconds);
        cfg.env = new LinkedHashMap<>();  // nothing injected into the program's environment through the agent API

        List<String> keys = a.has("targets") && !a.get("targets").isEmpty() ? Json.strings(a.get("targets")) : defaultTargets;
        if (keys.isEmpty()) throw new AgentError("invalid-argument", "Give targets (device keys).").valid(e.targets().stream().map(Target::key).toList());
        List<Target> targets = new ArrayList<>();
        for (String k : keys) targets.add(target(k));
        String goal = a.path("goal").asText("");
        String kind = a.path("kind").asText("");
        if (kind.isEmpty()) kind = !goal.isEmpty() && AgentConfigs.goalIds().contains(goal) ? Goals.get(goal).mode() : targets.size() == 1 ? "run" : "compare";
        if (kind.equals("run") && targets.size() != 1) {
            ObjectNode fixArgs = AgentConfigs.publicArgs(a);
            fixArgs.put("kind", "compare");
            throw new AgentError("invalid-argument", "kind run takes one target.").hint("Use kind compare for several.").fix("start_profile", fixArgs);
        }
        if (!a.has("repeat") && !kind.equals("sweep")) cfg.repetitions = Math.max(cfg.repetitions, DEFAULT_REPEAT);  // enough to test before/after
        List<String> tools = tools(a, kind, targets);
        Sweeps.Spec spec = kind.equals("sweep") ? sweepSpec(a, cfg) : null;
        int launches = AgentConfigs.launches(cfg, tools, targets.size(), spec == null ? 1 : spec.values().size());
        policy.checkLaunches(launches);
        ObjectNode sweepDict = null;
        if (spec != null) {
            sweepDict = Json.object();
            sweepDict.put("parameter", spec.parameter()).put("values", String.join(",", spec.values())).put("where", spec.where()).put("template", spec.template());
        }
        ObjectNode cfgJson = cfg.toJson();
        cfgJson.put("project", "");
        String command = Commands.commandLine(Commands.codeArgs(kind, cfgJson, keys, goal, tools, sweepDict), "", Command.IS_WINDOWS);
        ObjectNode built = null;
        boolean dryRun = a.path("dry_run").asBoolean(false);
        if (a.path("build").asBoolean(false) && !dryRun) built = build(cfg.project, progress, cancelled);
        if (dryRun) {
            ObjectNode out = Json.object();
            out.put("dry_run", true).put("kind", kind);
            out.set("targets", Json.toArray(keys));
            out.set("tools", Json.toArray(tools));
            out.put("launches", launches).put("time_limit_per_launch_s", cfg.timeoutS).put("equivalent_command", command);
            out.set("program", AgentConfigs.program(cfg));
            return out;
        }
        Session s;
        synchronized (lock) {
            guard.checkBusy(keys);
            s = switch (kind) {
                case "run" -> runner.start(e, cfg, targets.get(0), tools, false);
                case "compare" -> runner.startComparison(e, cfg, targets, tools, false);
                default -> Sweeps.start(runner, e, cfg, targets, tools, spec, false);
            };
            ObjectNode job = AgentConfigs.job(kind.equals("run") ? launches : targets.size() * (spec == null ? 1 : spec.values().size()), command);
            if (built != null) job.set("build", built);
            jobs.put(s.id(), job);
            guard.writeOwner(s.id());
        }
        return results.waitView(s.id(), a.get("wait_s"), progress, cancelled, 5);
    }

    ObjectNode rerun(ObjectNode a, Progress progress, BooleanSupplier cancelled) throws IOException {
        Session old = session(a.get("session").asText());
        if (old.origin().startsWith("remote:")) {
            ObjectNode r = Json.object();
            r.put("host", old.origin().substring("remote:".length())).put("from_session", old.id());
            if (a.has("wait_s")) r.set("wait_s", a.get("wait_s"));
            if (a.path("changes").has("repeat")) r.set("repeat", a.path("changes").get("repeat"));
            return remote.startRemote(r, progress, cancelled);
        }
        guard.checkReusable(old, true);
        JsonNode changes = a.path("changes");
        if (old.kind().equals("trace")) return rerunTrace(old, a, progress, cancelled);
        ObjectNode overrides = Json.object();
        Map<String, String> mapping = new LinkedHashMap<>();
        mapping.put("args", "app_args");
        mapping.put("jvm_options", "jvm_options");
        mapping.put("tasks", "device_tasks");
        mapping.put("repeat", "repetitions");
        mapping.put("max_repeat", "max_repetitions");
        mapping.put("warmup", "warmup_runs");
        mapping.forEach((key, field) -> { if (changes.has(key)) overrides.set(field, changes.get(key)); });
        if (overrides.has("jvm_options")) policy.checkJvmOptions(Json.strings(overrides.get("jvm_options")));
        if (changes.has("tool_options")) {
            ObjectNode merged = old.config().path("tool_options").isObject() ? ((ObjectNode) old.config().get("tool_options")).deepCopy() : Json.object();
            if (changes.get("tool_options").isObject()) merged.setAll((ObjectNode) changes.get("tool_options"));
            overrides.set("tool_options", AgentConfigs.toolOptions(merged));
        }
        overrides.put("timeout_s", Math.min(old.config().path("timeout_s").asDouble(policy.maxRunSeconds), policy.maxRunSeconds));
        overrides.putObject("env");
        ObjectNode merged = old.config().deepCopy();
        merged.setAll(overrides);
        RunConfig cfg = RunConfig.fromJson(merged);
        List<String> targets = targetsOf(old);
        int values = Math.max(1, old.config().path("sweep").path("values").size());
        policy.checkLaunches(AgentConfigs.launches(cfg, old.tools(), targets.size(), values));
        String compareWith = a.path("compare_with").asText("").isEmpty() ? null : session(a.get("compare_with").asText()).id();
        ObjectNode built = a.path("build").asBoolean(false) ? build(old.project(), progress, cancelled) : null;
        Session s;
        synchronized (lock) {
            guard.checkBusy(targets);
            s = runner.rerun(env(), old.id(), overrides, false);
            ObjectNode job = AgentConfigs.job(s.kind().equals("run") ? AgentConfigs.launches(cfg, old.tools(), 1, 1) : targets.size() * values, null);
            job.put("rerun_of", old.id());
            if (compareWith != null) job.put("compare_with", compareWith);
            if (built != null) job.set("build", built);
            jobs.put(s.id(), job);
            guard.writeOwner(s.id());
        }
        return results.waitView(s.id(), a.get("wait_s"), progress, cancelled, 5);
    }

    ObjectNode rerunTrace(Session old, ObjectNode a, Progress progress, BooleanSupplier cancelled) throws IOException {
        if (!a.path("changes").isEmpty() || a.path("build").asBoolean(false)) {
            throw new AgentError("invalid-argument", "An app recording is re-run as it was; record_app takes other settings.");
        }
        Session s;
        synchronized (lock) {
            guard.checkBusy(guard.allDevices());
            ObjectNode overrides = Json.object();
            overrides.put("timeout_s", Math.min(old.config().path("timeout_s").asDouble(policy.maxRunSeconds), policy.maxRunSeconds));
            s = runner.rerun(env(), old.id(), overrides, false);
            ObjectNode job = AgentConfigs.job(1, null);
            job.put("rerun_of", old.id());
            jobs.put(s.id(), job);
            guard.writeOwner(s.id());
        }
        return results.waitView(s.id(), a.get("wait_s"), progress, cancelled, 5);
    }

    ObjectNode jobStatus(ObjectNode a, Progress progress, BooleanSupplier cancelled) throws IOException {
        String sid = a.get("session").asText();
        if (remoteJobs.containsKey(sid)) return remote.remoteView(sid, a.get("wait_s"), progress, cancelled);
        session(sid);
        return results.waitView(sid, a.get("wait_s"), progress, cancelled, a.path("log_lines").asInt(5));
    }

    ObjectNode cancel(ObjectNode a) throws IOException {
        String sid = a.get("session").asText();
        ObjectNode out = Json.object();
        AgentRemote job = remoteJobs.get(sid);
        if (job != null) {
            job.cancel();
            out.put("session", job.id).put("status", "cancelled").put("host", job.host)
                    .put("note", "The local ssh was stopped; the run on the host ends within its time limit.");
            return out;
        }
        Session s = session(sid);
        if (!runner.handles.containsKey(s.id())) {
            String where = guard.liveness(s);
            if (where.equals("elsewhere")) {
                ObjectNode owner = guard.owner(s.id());
                ObjectNode fix = Json.object();
                fix.put("session", s.id()).put("wait_s", 30);
                throw new AgentError("not-finished", s.id() + " is running in another process"
                        + (owner != null ? " (pid " + owner.get("pid").asText() + ")" : "") + "; it can only be stopped there.")
                        .hint("The desktop app, the command line or another agent server started it.").fix("job_status", fix);
            }
            out.put("session", s.id()).put("status", where.equals("dead") ? "interrupted" : s.status()).put("note", "Not running.");
            return out;
        }
        runner.cancel(s.id());
        long deadline = System.currentTimeMillis() + 15_000;
        while (runner.handles.containsKey(s.id()) && System.currentTimeMillis() < deadline) sleep(50);
        out.put("session", s.id()).put("status", sessions.get(s.id()).status());
        return out;
    }

    // -- tools: results ---------------------------------------------------------------------------------

    ObjectNode findings(ObjectNode a) throws IOException {
        Session s = session(a.get("session").asText());
        guard.requireFinished(s);
        ObjectNode advice = Advisor.adviseSession(sessions, s.id(), null);
        ObjectNode out = Json.object();
        String wanted = a.path("finding").asText("");
        if (!wanted.isEmpty()) {
            Set<String> ids = new TreeSet<>();
            for (JsonNode run : advice.path("runs")) {
                for (JsonNode f : run.path("findings")) {
                    ids.add(f.path("id").asText());
                    if (f.path("id").asText().equals(wanted)) {
                        out.put("session", s.id());
                        out.set("target", run.get("target"));
                        out.set("run", run.get("session"));
                        out.set("finding", f);
                        out.set("code", AgentHints.codeHints(f, sourceRoots(s, a.path("sources").asText(""))));
                        return out;
                    }
                }
            }
            throw new AgentError("unknown-finding", "No finding " + PyFormat.repr(wanted) + " in " + s.id() + ".").valid(new ArrayList<>(ids));
        }
        Object[] brief = AgentResults.briefFindings(advice, a.path("min_severity").asText("low"), a.path("limit").asInt(5));
        out.put("session", s.id());
        out.set("findings", (ArrayNode) brief[0]);
        out.put("more", (Integer) brief[1]);
        out.set("next_actions", results.nextActions(s, advice));
        return out;
    }

    ObjectNode diffTool(ObjectNode a) throws IOException {
        Session after = session(a.get("after").asText());
        Session before;
        String against;
        if (!a.path("before").asText("").isEmpty()) {
            before = session(a.get("before").asText());
            against = "given";
        } else {
            Object[] ref = results.reference(after);
            before = (Session) ref[0];
            against = (String) ref[1];
            if (before == null) {
                throw new AgentError("invalid-argument", "No baseline or previous run to compare with.")
                        .hint("Give before, or pin one with the baseline tool.");
            }
        }
        for (Session s : List.of(before, after)) {
            if (!List.of("run", "trace", "attach", "import").contains(s.kind())) {
                throw new AgentError("invalid-argument", s.id() + " is a " + s.kind() + "; diff compares single runs.").valid(s.children());
            }
        }
        ObjectNode out = Json.object();
        out.set("diff", AgentResults.compactDiff(Comparison.diff(before, after), before, after, against));
        return out;
    }

    ObjectNode sessionsTool(ObjectNode a) {
        ArrayNode rows = Json.array();
        String project = a.path("project").asText(""), kind = a.path("kind").asText("");
        for (Session s : sessions.list()) {
            if (!s.parent().isEmpty() || (!project.isEmpty() && !s.project().equals(project)) || (!kind.isEmpty() && !s.kind().equals(kind))) continue;
            ObjectNode o = rows.addObject();
            o.put("session", s.id()).put("kind", s.kind()).put("status", s.status()).put("created", s.created())
                    .put("target", s.target() == null ? "" : s.target().path("key").asText(""));
            AgentJson.putNum(o, "wall_time_s", AgentJson.r(s.wallTime(), 4));
            if (s.project().isEmpty()) o.putNull("project"); else o.put("project", s.project());
        }
        int limit = a.path("limit").asInt(10);
        ArrayNode first = Json.array();
        for (int i = 0; i < Math.min(limit, rows.size()); i++) first.add(rows.get(i));
        ObjectNode out = Json.object();
        out.set("sessions", first);
        out.put("more", Math.max(0, rows.size() - limit));
        return out;
    }

    ObjectNode baseline(ObjectNode a) throws IOException {
        Session s = session(a.get("session").asText());
        String action = a.path("action").asText("show");
        ObjectNode out = Json.object();
        switch (action) {
            case "set" -> {
                guard.requireFinished(s);
                Baselines.set(sessions, s.id());
                out.put("baseline", s.id());
            }
            case "clear" -> {
                Baselines.clear(sessions, s.id());
                out.putNull("baseline");
            }
            default -> {
                Session base = Baselines.baselineFor(sessions, s);
                String current = Baselines.isBaseline(sessions, s) ? s.id() : base != null ? base.id() : null;
                if (current == null) out.putNull("baseline"); else out.put("baseline", current);
            }
        }
        return out;
    }

    ObjectNode readOutput(ObjectNode a) throws IOException {
        Session s = session(a.get("session").asText());
        if (!s.children().isEmpty()) {
            throw new AgentError("invalid-argument", s.id() + " is a " + s.kind() + "; read the output of one of its runs.").valid(s.children());
        }
        int index = a.path("pass").asInt(1);
        int passes = s.passes() == null ? 0 : s.passes().size();
        if (index > Math.max(1, passes)) {
            List<String> valid = new ArrayList<>();
            for (int i = 1; i <= passes; i++) valid.add(String.valueOf(i));
            throw new AgentError("invalid-argument", s.id() + " has " + passes + " pass(es).").valid(valid);
        }
        Path log = sessions.path(s.id()).resolve("pass-" + index).resolve("stdout.log");
        List<String> lines;
        try {
            lines = new String(Files.readAllBytes(log), StandardCharsets.UTF_8).lines().toList();
        } catch (IOException e) {
            lines = List.of();
        }
        if (!a.path("grep").asText("").isEmpty()) {
            Pattern p;
            try {
                p = Pattern.compile(a.get("grep").asText());
            } catch (PatternSyntaxException e) {
                throw new AgentError("invalid-argument", "grep is not a valid regular expression: " + e.getDescription());
            }
            lines = lines.stream().filter(x -> p.matcher(x).find()).toList();
        }
        int tail = a.path("tail").asInt(40);
        ObjectNode out = Json.object();
        out.put("session", s.id()).put("pass", index);
        out.set("lines", Json.toArray(lines.subList(Math.max(0, lines.size() - tail), lines.size()).stream()
                .map(x -> x.length() > 400 ? x.substring(0, 400) : x).toList()));
        out.put("omitted", Math.max(0, lines.size() - tail));
        return out;
    }


    /** Keep a result under {@code limit} characters of JSON by shortening its longest lists (see {@link AgentJson#trim}). */
    public static ObjectNode trim(ObjectNode result, int limit) {
        return AgentJson.trim(result, limit);
    }

    public static ObjectNode args(Object... kv) {
        ObjectNode o = Json.object();
        for (int i = 0; i < kv.length; i += 2) {
            Object v = kv[i + 1];
            if (v instanceof JsonNode n) o.set((String) kv[i], n);
            else if (v instanceof Integer n) o.put((String) kv[i], n);
            else if (v instanceof Boolean b) o.put((String) kv[i], b);
            else if (v instanceof List<?> l) o.set((String) kv[i], Json.toArray(l.stream().map(String::valueOf).toList()));
            else o.put((String) kv[i], String.valueOf(v));
        }
        return o;
    }

    // -- helpers --------------------------------------------------------------------------------------

    /** Where the program's Java sources are: the given folder (in the allowed folders), the project's folder, or the program's working folder. */
    List<Path> sourceRoots(Session s, String given) {
        if (!given.isEmpty()) {
            policy.checkPath(given, null);
            return List.of(AgentPolicy.real(Path.of(AgentPolicy.expand(given))));
        }
        if (!s.project().isEmpty()) {
            try {
                return List.of(Path.of(projects.get(s.project()).path("folder").asText("")));
            } catch (IOException | IllegalArgumentException ignored) {
                Log.swallowed(ignored);
                // a trace's group, not a saved project
            }
        }
        String wd = s.config() == null ? "" : s.config().path("working_dir").asText("");
        return wd.isEmpty() ? List.of() : List.of(Path.of(wd));
    }

    boolean buildable(String projectId) {
        if (projectId.isEmpty()) return false;
        try {
            String source = projects.get(projectId).path("source").asText("");
            return source.equals("maven") || source.equals("gradle");
        } catch (IOException | IllegalArgumentException e) {
            return false;
        }
    }

    ObjectNode build(String projectId, Progress progress, BooleanSupplier cancelled) throws IOException {
        if (projectId == null || projectId.isEmpty()) {
            throw new AgentError("invalid-argument", "build needs a registered project; this program has none.")
                    .hint("Build it yourself, or register it with `tornado-perf project create FOLDER`.");
        }
        guard.checkBusy();  // do not build (and load the machine) while something is measured
        if (progress != null) progress.report(0, null, "building");
        return AgentBuild.build(project(projectId), policy.maxBuildSeconds, cancelled);
    }

    Session session(String sid) {
        if (sid == null || sid.isEmpty() || sessions.validIds(List.of(sid)).isEmpty()) {
            throw new AgentError("unknown-session", "No session " + PyFormat.repr(sid == null ? "" : sid) + ".").hint("See the sessions tool.");
        }
        try {
            return sessions.get(sid);
        } catch (IOException | IllegalArgumentException | UncheckedIOException e) {
            throw new AgentError("unknown-session", "No session " + PyFormat.repr(sid) + ".").hint("See the sessions tool.");
        }
    }

    ObjectNode project(String pid) {
        try {
            return projects.get(pid);
        } catch (IOException | IllegalArgumentException e) {
            throw new AgentError("unknown-project", "No project " + PyFormat.repr(pid) + ".")
                    .valid(projects.list().stream().map(p -> p.path("id").asText()).toList());
        }
    }

    Target target(String key) {
        Target t = env().target(key);
        if (t == null) throw new AgentError("unknown-target", "No target " + PyFormat.repr(key) + " on this machine.").valid(env().targets().stream().map(Target::key).toList());
        return t;
    }

    List<String> targetsOf(Session s) throws IOException {
        if (!s.children().isEmpty()) {
            LinkedHashSet<String> keys = new LinkedHashSet<>();
            for (Session c : results.children(s)) keys.add(c.target().path("key").asText(""));
            return new ArrayList<>(keys);
        }
        String key = s.target() == null ? "" : s.target().path("key").asText("");
        return key.isEmpty() ? List.of() : List.of(key);
    }

    List<String> tools(ObjectNode a, String kind, List<Target> targets) {
        if (a.has("tools") && !a.get("tools").isEmpty()) return Json.strings(a.get("tools"));
        String goal = a.path("goal").asText("");
        if (goal.isEmpty()) return targets.stream().allMatch(t -> t.backend.equals("java")) ? List.of("jfr") : List.of("tornado-profiler");
        if (!AgentConfigs.goalIds().contains(goal)) throw new AgentError("unknown-goal", "No goal " + PyFormat.repr(goal) + ".").valid(new ArrayList<>(new TreeSet<>(AgentConfigs.goalIds())));
        Goals.Goal g = Goals.get(goal);
        if (!g.targets().contains("code")) {
            throw new AgentError("unknown-goal", "The goal " + PyFormat.repr(goal) + " is not for programs started here.")
                    .valid(Goals.GOALS.stream().filter(x -> x.targets().contains("code")).map(Goals.Goal::id).toList());
        }
        if (!g.mode().equals(kind) && !(kind.equals("sweep") && g.mode().equals("run"))) { // a sweep runs the goal at every value
            ObjectNode fixArgs = AgentConfigs.publicArgs(a);
            fixArgs.put("kind", g.mode());
            throw new AgentError("goal-needs-kind", "The goal " + PyFormat.repr(goal) + " needs kind " + g.mode() + ".").fix("start_profile", fixArgs);
        }
        List<String> tools = Goals.tools(goal, "code", env(), targets, null);
        if (tools.isEmpty()) throw new AgentError("cannot-run", "None of the data sources of " + PyFormat.repr(goal) + " are installed here.").hint("See environment.tools.");
        return tools;
    }

    Sweeps.Spec sweepSpec(ObjectNode a, RunConfig cfg) {
        JsonNode sw = a.get("sweep");
        if (sw == null || sw.isEmpty()) throw new AgentError("invalid-argument", "kind sweep needs sweep.values (and a {size} placeholder in args).");
        List<String> values = sw.get("values").isTextual() ? Sweeps.parseValues(sw.get("values").asText()) : Json.strings(sw.get("values"));
        Sweeps.Spec spec = new Sweeps.Spec(sw.path("param").asText(""), values, sw.path("where").asText("arg"), sw.path("template").asText(""));
        if (spec.where().equals("arg")) {
            String token = "{" + spec.parameter() + "}";
            if (Stream.of(cfg.appArgs, cfg.baselineArgs, cfg.jvmOptions).flatMap(List::stream).noneMatch(x -> x.contains(token))) {
                throw new AgentError("invalid-argument", "The program arguments have no " + token + " placeholder.")
                        .hint("Set args with " + token + " where the program takes the value, e.g. [\"--size\", \"" + token + "\"]. Current args: " + cfg.appArgs);
            }
        }
        return spec;
    }


    // -- arguments --------------------------------------------------------------------------------------

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
