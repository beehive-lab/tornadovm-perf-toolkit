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
 * The agent API (a port of agent/api.py): the operations an AI agent uses to profile, read findings and verify
 * changes. One entry point, {@link #call}: tool name + JSON arguments -> JSON result. The MCP server and
 * {@code tornado-perf agent call} are thin transports over it; the tool definitions are tools.json, shared with the
 * Python edition.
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
    private final Object lock = new Object();
    private volatile Environment env;
    private final Map<String, ObjectNode> defs = new LinkedHashMap<>();

    public AgentApi(Settings settings, AgentPolicy policy, boolean waitForever) {
        this.settings = settings;
        this.policy = policy;
        this.sessions = new SessionStore(settings.sessionsPath());
        this.projects = new Projects(settings.projectsPath());
        this.runner = new Runner(sessions);
        this.waitForever = waitForever;
        for (JsonNode d : toolDefinitions()) defs.put(d.get("name").asText(), (ObjectNode) d);
    }

    /** The tool definitions (tools.json of the Python edition, packaged as a resource). */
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
        validate(a, defs.get(name).get("inputSchema"), name);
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
            JsonNode e = remoteCall(host, List.of("system")).path("environment");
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
        if (!host.isEmpty()) remoteCall(host, List.of("project", "list")).path("projects").forEach(rows::add);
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
            checkBusy(allDevices());
            s = Trace.start(runner, env(), Trace.Config.fromJson(cfg), false);
            jobs.put(s.id(), job(1, null));
            writeOwner(s.id());
        }
        return waitView(s.id(), a.get("wait_s"), progress, cancelled, 5);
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
            checkBusy(allDevices());
            s = Attach.start(runner, env(), pid, procs.get(pid).main(), used, duration, a.path("name").asText(""), false);
            jobs.put(s.id(), job(1, null));
            writeOwner(s.id());
        }
        JsonNode waitS = a.has("wait_s") ? a.get("wait_s") : Json.MAPPER.getNodeFactory().numberNode(Math.max(DEFAULT_WAIT_S, duration + 10));
        ObjectNode result = waitView(s.id(), waitS, progress, cancelled, 5);
        if (!refused.isEmpty()) {
            String note = "Not recorded: " + String.join(", ", refused) + " (it loads an agent into the JVM; the server allows it with "
                    + "attach_agents in its policy).";
            result.put("note", result.has("note") ? result.get("note").asText() + " " + note : note);
        }
        return result;
    }

    // -- tools: running ---------------------------------------------------------------------------------

    static ObjectNode job(int total, String command) {
        ObjectNode j = Json.object();
        j.put("total", total).put("started", System.currentTimeMillis());
        if (command != null) j.put("command", command);
        return j;
    }

    ObjectNode startProfile(ObjectNode a, Progress progress, BooleanSupplier cancelled) throws IOException {
        if (!a.path("host").asText("").isEmpty()) return startRemote(a, progress, cancelled);
        Environment e = env();
        long sources = Stream.of("project", "app", "from_session").filter(k -> truthy(a.get(k))).count();
        if (sources != 1) {
            throw new AgentError("app-missing", "Give exactly one of project, app or from_session.")
                    .hint("See the projects tool, or an earlier session id from sessions.");
        }
        List<String> defaultTargets = new ArrayList<>();
        RunConfig cfg;
        if (truthy(a.get("project"))) {
            if (!policy.allowProjects) throw new AgentError("policy-denied", "This server does not run projects.");
            cfg = projectConfig(project(a.get("project").asText()));
        } else if (truthy(a.get("from_session"))) {
            Session old = session(a.get("from_session").asText());
            checkReusable(old, false);
            cfg = RunConfig.fromJson(old.config());
            defaultTargets = targetsOf(old);
        } else {
            policy.checkApp(a.get("app"));
            cfg = appConfig(a.get("app"));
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
            cfg.toolOptions = toolOptions(merged);
        }
        cfg.timeoutS = Math.min(cfg.timeoutS > 0 ? cfg.timeoutS : policy.maxRunSeconds, policy.maxRunSeconds);
        cfg.env = new LinkedHashMap<>();  // nothing injected into the program's environment through the agent API

        List<String> keys = a.has("targets") && !a.get("targets").isEmpty() ? Json.strings(a.get("targets")) : defaultTargets;
        if (keys.isEmpty()) throw new AgentError("invalid-argument", "Give targets (device keys).").valid(e.targets().stream().map(Target::key).toList());
        List<Target> targets = new ArrayList<>();
        for (String k : keys) targets.add(target(k));
        String goal = a.path("goal").asText("");
        String kind = a.path("kind").asText("");
        if (kind.isEmpty()) kind = !goal.isEmpty() && goalIds().contains(goal) ? Goals.get(goal).mode() : targets.size() == 1 ? "run" : "compare";
        if (kind.equals("run") && targets.size() != 1) {
            ObjectNode fixArgs = publicArgs(a);
            fixArgs.put("kind", "compare");
            throw new AgentError("invalid-argument", "kind run takes one target.").hint("Use kind compare for several.").fix("start_profile", fixArgs);
        }
        if (!a.has("repeat") && !kind.equals("sweep")) cfg.repetitions = Math.max(cfg.repetitions, DEFAULT_REPEAT);  // enough to test before/after
        List<String> tools = tools(a, kind, targets);
        Sweeps.Spec spec = kind.equals("sweep") ? sweepSpec(a, cfg) : null;
        int launches = launches(cfg, tools, targets.size(), spec == null ? 1 : spec.values().size());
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
            out.set("program", program(cfg));
            return out;
        }
        Session s;
        synchronized (lock) {
            checkBusy(keys);
            s = switch (kind) {
                case "run" -> runner.start(e, cfg, targets.get(0), tools, false);
                case "compare" -> runner.startComparison(e, cfg, targets, tools, false);
                default -> Sweeps.start(runner, e, cfg, targets, tools, spec, false);
            };
            ObjectNode job = job(kind.equals("run") ? launches : targets.size() * (spec == null ? 1 : spec.values().size()), command);
            if (built != null) job.set("build", built);
            jobs.put(s.id(), job);
            writeOwner(s.id());
        }
        return waitView(s.id(), a.get("wait_s"), progress, cancelled, 5);
    }

    ObjectNode rerun(ObjectNode a, Progress progress, BooleanSupplier cancelled) throws IOException {
        Session old = session(a.get("session").asText());
        if (old.origin().startsWith("remote:")) {
            ObjectNode r = Json.object();
            r.put("host", old.origin().substring("remote:".length())).put("from_session", old.id());
            if (a.has("wait_s")) r.set("wait_s", a.get("wait_s"));
            if (a.path("changes").has("repeat")) r.set("repeat", a.path("changes").get("repeat"));
            return startRemote(r, progress, cancelled);
        }
        checkReusable(old, true);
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
            overrides.set("tool_options", toolOptions(merged));
        }
        overrides.put("timeout_s", Math.min(old.config().path("timeout_s").asDouble(policy.maxRunSeconds), policy.maxRunSeconds));
        overrides.putObject("env");
        ObjectNode merged = old.config().deepCopy();
        merged.setAll(overrides);
        RunConfig cfg = RunConfig.fromJson(merged);
        List<String> targets = targetsOf(old);
        int values = Math.max(1, old.config().path("sweep").path("values").size());
        policy.checkLaunches(launches(cfg, old.tools(), targets.size(), values));
        String compareWith = a.path("compare_with").asText("").isEmpty() ? null : session(a.get("compare_with").asText()).id();
        ObjectNode built = a.path("build").asBoolean(false) ? build(old.project(), progress, cancelled) : null;
        Session s;
        synchronized (lock) {
            checkBusy(targets);
            s = runner.rerun(env(), old.id(), overrides, false);
            ObjectNode job = job(s.kind().equals("run") ? launches(cfg, old.tools(), 1, 1) : targets.size() * values, null);
            job.put("rerun_of", old.id());
            if (compareWith != null) job.put("compare_with", compareWith);
            if (built != null) job.set("build", built);
            jobs.put(s.id(), job);
            writeOwner(s.id());
        }
        return waitView(s.id(), a.get("wait_s"), progress, cancelled, 5);
    }

    ObjectNode rerunTrace(Session old, ObjectNode a, Progress progress, BooleanSupplier cancelled) throws IOException {
        if (!a.path("changes").isEmpty() || a.path("build").asBoolean(false)) {
            throw new AgentError("invalid-argument", "An app recording is re-run as it was; record_app takes other settings.");
        }
        Session s;
        synchronized (lock) {
            checkBusy(allDevices());
            ObjectNode overrides = Json.object();
            overrides.put("timeout_s", Math.min(old.config().path("timeout_s").asDouble(policy.maxRunSeconds), policy.maxRunSeconds));
            s = runner.rerun(env(), old.id(), overrides, false);
            ObjectNode job = job(1, null);
            job.put("rerun_of", old.id());
            jobs.put(s.id(), job);
            writeOwner(s.id());
        }
        return waitView(s.id(), a.get("wait_s"), progress, cancelled, 5);
    }

    ObjectNode jobStatus(ObjectNode a, Progress progress, BooleanSupplier cancelled) throws IOException {
        String sid = a.get("session").asText();
        if (remoteJobs.containsKey(sid)) return remoteView(sid, a.get("wait_s"), progress, cancelled);
        session(sid);
        return waitView(sid, a.get("wait_s"), progress, cancelled, a.path("log_lines").asInt(5));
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
            String where = liveness(s);
            if (where.equals("elsewhere")) {
                ObjectNode owner = owner(s.id());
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
        requireFinished(s);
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
        Object[] brief = briefFindings(advice, a.path("min_severity").asText("low"), a.path("limit").asInt(5));
        out.put("session", s.id());
        out.set("findings", (ArrayNode) brief[0]);
        out.put("more", (Integer) brief[1]);
        out.set("next_actions", nextActions(s, advice));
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
            Object[] ref = reference(after);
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
        out.set("diff", compactDiff(Comparison.diff(before, after), before, after, against));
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
            putNum(o, "wall_time_s", r(s.wallTime(), 4));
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
                requireFinished(s);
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

    // -- waiting, progress and results ---------------------------------------------------------------------

    ObjectNode waitView(String sid, JsonNode waitS, Progress progress, BooleanSupplier cancelled, int logLines) throws IOException {
        double wait = Math.min(waitS == null || waitS.isNull() ? DEFAULT_WAIT_S : waitS.asDouble(), policy.maxWaitS);
        long deadline = System.currentTimeMillis() + (long) (wait * 1000);
        while (true) {
            boolean here = runner.handles.containsKey(sid);
            if (!here && !liveness(sessions.get(sid)).equals("elsewhere")) break;
            if (waitForever && here) deadline = System.currentTimeMillis() + 1000;  // one-shot command line: its own run ends first
            if (System.currentTimeMillis() >= deadline || cancelled.getAsBoolean()) break;
            if (progress != null && here) {
                ObjectNode p = progressOf(sid);
                progress.report(p.path("done").asDouble(), p.hasNonNull("total") ? p.get("total").asInt() : null, p.path("current").asText());
            }
            sleep(here ? 200 : 500);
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
        ObjectNode job = jobs.getOrDefault(sid, Json.object());
        Runner.Handle h = runner.handles.get(sid);
        Session s = sessions.get(sid);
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

    static ObjectNode args(Object... kv) {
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

    ObjectNode view(String sid, int logLines) throws IOException {
        Session s = sessions.get(sid);
        Runner.Handle h = runner.handles.get(sid);
        if (h != null) {
            List<String> log = h.child() != null ? h.child().tail(Math.max(1, logLines)) : h.tail(Math.max(1, logLines));
            ObjectNode out = Json.object();
            out.put("session", sid).put("kind", s.kind()).put("status", Session.RUNNING);
            out.set("progress", progressOf(sid));
            out.set("recent_output", Json.toArray(logLines == 0 ? List.of() : log.stream().map(x -> x.length() > 300 ? x.substring(0, 300) : x).toList()));
            ArrayNode next = out.putArray("next_actions");
            next.add(action("job_status", args("session", sid, "wait_s", 30), "Wait for the result."));
            next.add(action("cancel", args("session", sid), "Stop it."));
            return out;
        }
        if (s.status().equals(Session.RUNNING) || s.status().equals(Session.PENDING)) {
            ObjectNode out = Json.object();
            out.put("session", sid).put("kind", s.kind());
            if (liveness(s).equals("elsewhere")) {
                ObjectNode owner = owner(sid);
                out.put("status", Session.RUNNING).put("elsewhere", true).put("note", "Running in another process ("
                        + (owner != null ? "agent server, pid " + owner.get("pid").asText() : "the desktop app or the command line")
                        + "); progress is not available here.");
                out.putArray("next_actions").add(action("job_status", args("session", sid, "wait_s", 30), "Wait for the result."));
                return out;
            }
            out.put("status", "interrupted").put("note", "It was running in a process that has ended; its results are incomplete.");
            out.putArray("next_actions").add(action("rerun", args("session", sid), "Run it again."));
            return out;
        }
        return result(s);
    }

    ObjectNode result(Session s) throws IOException {
        ObjectNode job = jobs.getOrDefault(s.id(), Json.object());
        ObjectNode out = Json.object();
        out.put("session", s.id()).put("kind", s.kind()).put("status", s.status());
        if (!s.message().isEmpty()) out.put("message", s.message().length() > 1200 ? s.message().substring(s.message().length() - 1200) : s.message());
        if (s.status().equals(Session.FAILED) && s.kind().equals("run")) out.set("output_tail", readOutput(args("session", s.id(), "tail", 15)).get("lines"));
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
                putNum(o, "wall_time_s", r(num(row, "wall_time_s"), 4));
                putNum(o, "cv", r(num(row, "wall_time_cv"), 3));
                putNum(o, "speedup", r(num(row, "speedup"), 3));
            }
            c.set("baseline", comp.get("baseline"));
            advice = Advisor.adviseSession(sessions, s.id(), null);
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
                    putNum(times, f.getKey(), r(v, 4));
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
            advice = Advisor.adviseSession(sessions, s.id(), null);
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
                    putNum(m, "value", r(num(row, "value"), 3));
                    m.set("unit", row.get("unit"));
                }
                ArrayNode phases = o.putArray("phases");
                for (JsonNode p : app.path("steps").path("phases")) {
                    ObjectNode x = phases.addObject();
                    x.set("phase", p.get("phase"));
                    x.set("steps", p.get("steps"));
                    putNum(x, "median_ms", ms(num(p, "median_ns")));
                    putNum(x, "p90_ms", ms(num(p, "p90_ns")));
                    putNum(x, "first_ms", ms(num(p, "first_ns")));
                }
            }
            advice = Advisor.adviseSession(sessions, s.id(), null);
            Session before = null;
            String against = "";
            String rerunOf = job.path("rerun_of").asText("");
            if (!job.path("compare_with").asText("").isEmpty()) {
                before = sessions.get(job.get("compare_with").asText());
                against = "given";
            } else if (!rerunOf.isEmpty() && sessions.get(rerunOf).kind().equals(s.kind())) {
                before = sessions.get(rerunOf);
                against = "rerun_of";
                Object[] ref = Baselines.referenceFor(sessions, s);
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
            out.put("is_baseline", Baselines.isBaseline(sessions, s));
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
        for (String c : sessions.validIds(s.children())) out.add(sessions.get(c));
        return out;
    }

    /** Ready-made calls for what to try next: the findings' next goals and experiments, then the before/after check of a code change. */
    ArrayNode nextActions(Session s, JsonNode advice) throws IOException {
        ArrayNode actions = Json.array();
        Set<String> seen = new LinkedHashSet<>();
        List<String> keys = targetsOf(s);
        List<String> allKeys = env().targets().stream().map(Target::key).toList();
        String host = s.origin().startsWith("remote:") ? s.origin().substring("remote:".length()) : "";
        java.util.function.BiConsumer<ObjectNode, String[]> add = (act, extra) -> {
            if (!host.isEmpty() && act.get("tool").asText().equals("start_profile")) ((ObjectNode) act.get("arguments")).put("host", host);
            String key = act.get("tool").asText() + " " + sortedJson(act.get("arguments"));
            if (!seen.contains(key) && actions.size() < 5) {
                seen.add(key);
                if (extra != null) act.put(extra[0], extra[1]);
                actions.add(act);
            }
        };
        if (s.status().equals(Session.FAILED)) {
            if (s.kind().equals("run")) add.accept(action("read_output", args("session", s.id(), "tail", 80), "See why the program failed."), null);
            return actions;
        }
        if (s.kind().equals("trace") && !s.config().path("app").asText("").isEmpty() && s.status().equals(Session.COMPLETED)) {
            Map<String, String> depths = Map.of("breakdown", "detailed", "kernels", "detailed", "java", "java");
            for (JsonNode run : advice.path("runs")) {
                for (JsonNode f : run.path("findings")) {
                    String depth = depths.get(f.path("next").path("goal").asText(""));
                    if (!f.path("severity").asText().equals("info") && depth != null && !depth.equals(s.config().path("app_depth").asText(""))) {
                        add.accept(action("record_app", args("app", s.config().get("app").asText(), "depth", depth,
                                "settings", s.config().path("app_values").isObject() ? s.config().get("app_values") : Json.object()),
                                f.path("title").asText() + ": record at depth " + depth + "."), null);
                    }
                }
            }
            add.accept(action("rerun", args("session", s.id()), "After a change to the app, record again: the result has a before/after diff."), null);
            return actions;
        }
        if (!List.of("run", "comparison", "sweep").contains(s.kind()) || !s.status().equals(Session.COMPLETED)) return actions;
        boolean hasSize = Stream.concat(Json.strings(s.config().get("app_args")).stream(), Json.strings(s.config().get("baseline_args")).stream())
                .anyMatch(x -> x.contains("{size}"));
        boolean changesCode = false;
        for (JsonNode run : advice.path("runs")) {
            List<String> runKeys = s.kind().equals("comparison")
                    ? List.of(sessions.get(run.path("session").asText()).target().path("key").asText("")) : keys;
            for (JsonNode f : run.path("findings")) {
                if (f.path("severity").asText().equals("info")) continue;
                if (f.path("tasks").size() > 0) changesCode = true;
                String title = f.path("title").asText();
                String why = f.path("next").isObject() ? title + ": " + f.path("next").path("label").asText() : title;
                String nxt = f.path("next").path("goal").asText("");
                String tryKind = f.path("try_it").path("kind").asText("");
                if (tryKind.equals("repetitions")) {
                    add.accept(action("rerun", args("session", s.id(), "changes", args("repeat", 5)), title + ": measure again with 5 repetitions."), null);
                }
                if (tryKind.equals("parameter-sweep") && s.kind().equals("run")) {
                    boolean hasWg = Json.strings(s.config().get("app_args")).stream().anyMatch(x -> x.contains("{wg}"));
                    add.accept(action("start_profile", args("from_session", s.id(), "kind", "sweep", "targets", keys,
                            "sweep", args("param", "wg", "values", "32,64,128,256")), title + ": sweep the work-group size."),
                            hasWg ? null : new String[]{"needs", "args with a {wg} placeholder for the local work size the program passes to "
                                    + "WorkerGrid.setLocalWork (see the code hints of this finding)"});
                } else if (nxt.equals("devices") || tryKind.equals("compare-devices")) {
                    add.accept(action("start_profile", args("from_session", s.id(), "goal", "devices", "kind", "compare", "targets", allKeys),
                            nxt.equals("devices") ? why : title + ": compare all devices."), null);
                } else if (nxt.equals("size") || tryKind.equals("size-sweep")) {
                    List<String> ts = new ArrayList<>(new LinkedHashSet<>(Stream.concat(runKeys.stream(), Stream.of("java")).toList()));
                    ObjectNode act = action("start_profile", args("from_session", s.id(), "goal", "size", "kind", "sweep", "targets", ts,
                            "sweep", args("param", "size", "values", "256..16384x4")), why);
                    add.accept(act, hasSize ? null : new String[]{"needs", "args with a {size} placeholder where the program takes its input size (set args)"});
                } else if (!nxt.isEmpty() && goalIds().contains(nxt) && Goals.get(nxt).mode().equals("run") && s.kind().equals("run")) {
                    add.accept(action("start_profile", args("from_session", s.id(), "goal", nxt, "kind", "run"), why), null);
                } else if (!nxt.isEmpty() && goalIds().contains(nxt) && s.kind().equals("comparison") && Goals.get(nxt).mode().equals("run")
                        && !runKeys.get(0).isEmpty()) {
                    add.accept(action("start_profile", args("from_session", run.path("session").asText(), "goal", nxt, "kind", "run"), why), null);
                }
            }
        }
        if (changesCode && s.kind().equals("run")) {
            add.accept(action("findings", args("session", s.id(), "finding", topId(advice)), "Details and prompt_context of the top finding, for a code change."), null);
            if (buildable(s.project())) {
                add.accept(action("rerun", args("session", s.id(), "build", true), "After changing the code, build and run again: the result has a before/after diff."), null);
            } else {
                add.accept(action("rerun", args("session", s.id()), "After changing the code (and rebuilding), run again: the result has a before/after diff."), null);
            }
        }
        return actions;
    }

    /** When a before/after is not conclusive: measure the new run again with more launches, against the same reference. */
    static ObjectNode moreLaunches(JsonNode d) {
        if (d == null || !d.isObject()) return null;
        JsonNode test = d.path("test");
        int n = 0;
        for (JsonNode x : test.path("n")) n = Math.max(n, x.asInt());
        int repeat;
        String why;
        if (!test.has("p_value")) {  // single launches: even a "significant" change may be noise
            repeat = 3;
            why = "Measured with single launches: run again with 3 to test the change.";
        } else if (!d.path("significant").asBoolean(false) && test.get("p_value").asDouble() < 0.2 && n < 15) {
            return action("rerun", args("session", d.get("after").asText(), "changes", args("repeat", 5, "max_repeat", 15),
                    "compare_with", d.get("before").asText()), "Not conclusive yet (p = " + test.get("p_value").asText()
                    + "): run the current code again, launching until its mean is known within 1% (5 to 15 launches), compared with the same reference.");
        } else {
            return null;
        }
        return action("rerun", args("session", d.get("after").asText(), "changes", args("repeat", repeat), "compare_with", d.get("before").asText()), why);
    }

    static String sortedJson(JsonNode n) {
        if (n.isObject()) {
            List<String> names = new ArrayList<>();
            n.fieldNames().forEachRemaining(names::add);
            names.sort(null);
            StringBuilder sb = new StringBuilder("{");
            for (String k : names) sb.append(k).append(':').append(sortedJson(n.get(k))).append(',');
            return sb.append('}').toString();
        }
        return n.toString();
    }

    // -- helpers --------------------------------------------------------------------------------------

    /** The baseline or previous run; for a program without a project, the previous completed run of the same program on the same device. */
    Object[] reference(Session s) {
        Object[] ref = Baselines.referenceFor(sessions, s);
        if (ref[0] != null || !s.project().isEmpty() || !s.kind().equals("run")) return ref;
        List<String> same = List.of("name", "mode", "main_class", "jar", "java_file", "classpath");
        for (Session o : sessions.list()) {  // newest first
            if (!o.id().equals(s.id()) && o.kind().equals("run") && o.status().equals(Session.COMPLETED) && o.project().isEmpty()
                    && o.created().compareTo(s.created()) <= 0 && o.target().path("key").asText("").equals(s.target().path("key").asText(""))
                    && o.name().equals(s.name()) && same.stream().allMatch(k -> o.config().path(k).equals(s.config().path(k)))) {
                return new Object[]{o, "previous"};
            }
        }
        return new Object[]{null, ""};
    }

    void checkHost(String host) {
        if (!policy.remoteHosts.contains(host)) {
            throw new AgentError("policy-denied", "This server does not run on " + PyFormat.repr(host) + ".")
                    .hint("A person can allow a host with --allow-host HOST (ssh destination).").valid(policy.remoteHosts);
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
        return settings.remoteCommand == null || settings.remoteCommand.isEmpty() ? "tornado-perf" : settings.remoteCommand;
    }

    ObjectNode startRemote(ObjectNode a, Progress progress, BooleanSupplier cancelled) throws IOException {
        String host = a.get("host").asText();
        checkHost(host);
        if (truthy(a.get("app")) || a.path("build").asBoolean(false) || truthy(a.get("jvm_options"))) {
            throw new AgentError("policy-denied", "On a remote host the agent API runs projects registered there and sessions recorded there, "
                    + "without programs given by path, builds or JVM options.").hint("See projects with host=" + PyFormat.repr(host) + ".");
        }
        ObjectNode cfg;
        List<String> keys;
        if (truthy(a.get("project"))) {
            if (a.has("args") && !a.get("args").isNull()) throw new AgentError("invalid-argument", "A project runs with its own arguments.");
            cfg = Json.object();
            cfg.put("project", a.get("project").asText());
            keys = Json.strings(a.get("targets"));
        } else if (truthy(a.get("from_session"))) {
            Session old = session(a.get("from_session").asText());
            if (!old.origin().equals("remote:" + host)) {
                throw new AgentError("untrusted-session", old.id() + " was not recorded on " + host + ".").hint("Re-run a session on the host it was recorded on.");
            }
            cfg = old.config().deepCopy();
            cfg.remove("sweep");
            if (a.has("args")) cfg.set("app_args", a.get("args"));
            if (a.has("baseline_args")) cfg.set("baseline_args", a.get("baseline_args"));
            keys = a.has("targets") && !a.get("targets").isEmpty() ? Json.strings(a.get("targets")) : targetsOf(old);
        } else {
            throw new AgentError("app-missing", "Give project (registered on the host) or from_session.");
        }
        if (keys.isEmpty()) throw new AgentError("invalid-argument", "Give targets (device keys on the host).").fix("environment", args("host", host));
        if (a.has("tasks")) cfg.set("device_tasks", a.get("tasks"));
        cfg.put("repetitions", a.has("repeat") ? a.get("repeat").asInt() : cfg.path("repetitions").asInt(0) > 0 ? cfg.get("repetitions").asInt() : 3);
        if (a.has("warmup")) cfg.put("warmup_runs", a.get("warmup").asInt());
        String goal = a.path("goal").asText("");
        if (!goal.isEmpty() && !goalIds().contains(goal)) throw new AgentError("unknown-goal", "No goal " + PyFormat.repr(goal) + ".").valid(new ArrayList<>(new TreeSet<>(goalIds())));
        String kind = a.path("kind").asText("");
        if (kind.isEmpty()) kind = !goal.isEmpty() ? Goals.get(goal).mode() : keys.size() == 1 ? "run" : "compare";
        ObjectNode sweep = null;
        int values = 1;
        if (kind.equals("sweep")) {
            JsonNode sw = a.path("sweep");
            if (!truthy(sw.get("values"))) throw new AgentError("invalid-argument", "kind sweep needs sweep.values.");
            List<String> vals = sw.get("values").isTextual() ? Sweeps.parseValues(sw.get("values").asText()) : Json.strings(sw.get("values"));
            values = vals.size();
            sweep = Json.object();
            sweep.put("parameter", sw.path("param").asText("").isEmpty() ? "size" : sw.get("param").asText()).put("values", String.join(",", vals))
                    .put("where", sw.path("where").asText("arg")).put("template", sw.path("template").asText(""));
        }
        int perRun = cfg.path("repetitions").asInt(1) + cfg.path("warmup_runs").asInt(0);
        int total = perRun * keys.size() * values;
        policy.checkLaunches(total);
        List<String> cliArgs = Commands.codeArgs(kind, cfg, keys, goal, a.has("tools") ? Json.strings(a.get("tools")) : null, sweep);
        String command = Commands.commandLine(cliArgs, host, Command.IS_WINDOWS);
        if (a.path("dry_run").asBoolean(false)) {
            ObjectNode out = Json.object();
            out.put("dry_run", true).put("host", host).put("kind", kind);
            out.set("targets", Json.toArray(keys));
            out.put("launches", total).put("equivalent_command", command);
            return out;
        }
        List<String> busy = remoteJobs.values().stream().filter(j -> j.running() && j.host.equals(host)).map(j -> j.id).toList();
        if (!busy.isEmpty()) throw new AgentError("busy", "A profile is already running on " + host + ".").valid(busy);
        AgentRemote job = new AgentRemote(host, cliArgs, remoteCommand(), sessions, total).start();
        remoteJobs.put(job.id, job);
        jobs.put(job.id, job(total, command));
        return remoteView(job.id, a.get("wait_s"), progress, cancelled);
    }

    ObjectNode remoteView(String jid, JsonNode waitS, Progress progress, BooleanSupplier cancelled) throws IOException {
        AgentRemote job = remoteJobs.get(jid);
        double wait = Math.min(waitS == null || waitS.isNull() ? DEFAULT_WAIT_S : waitS.asDouble(), policy.maxWaitS);
        long deadline = System.currentTimeMillis() + (long) (wait * 1000);
        while (job.running() && !cancelled.getAsBoolean()) {
            if (System.currentTimeMillis() >= deadline && !waitForever) break;
            if (progress != null) progress.report(0, null, "running on " + job.host);
            sleep(500);
        }
        if (job.running()) {
            ObjectNode out = Json.object();
            out.put("session", jid).put("status", Session.RUNNING).put("host", job.host)
                    .put("elapsed_s", Math.round((System.currentTimeMillis() - job.started) / 100.0) / 10.0)
                    .put("note", "Running on " + job.host + "; the session is copied here when it ends.");
            ArrayNode next = out.putArray("next_actions");
            next.add(action("job_status", args("session", jid, "wait_s", 60), "Wait for the result."));
            next.add(action("cancel", args("session", jid), "Stop waiting."));
            return out;
        }
        if (job.error != null) throw job.error;
        ObjectNode out = result(job.session);
        ObjectNode remote = out.putObject("remote");
        remote.put("host", job.host).put("job", jid);
        JsonNode rid = job.remote.path("session").path("id");
        if (rid.isMissingNode()) remote.putNull("session"); else remote.set("session", rid);
        out.put("equivalent_command", jobs.getOrDefault(jid, Json.object()).path("command").asText(""));
        return out;
    }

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
        checkBusy();  // do not build (and load the machine) while something is measured
        if (progress != null) progress.report(0, null, "building");
        return AgentBuild.build(project(projectId), policy.maxBuildSeconds, cancelled);
    }

    void writeOwner(String sid) {
        try {
            ObjectNode o = Json.object();
            o.put("pid", ProcessHandle.current().pid()).put("host", MeasureLock.host());
            Files.writeString(sessions.path(sid).resolve(OWNER_FILE), Json.compact(o));
        } catch (IOException ignored) {
            // only for other processes' status reports
        }
    }

    ObjectNode owner(String sid) {
        try {
            JsonNode n = Json.read(sessions.path(sid).resolve(OWNER_FILE));
            return n instanceof ObjectNode o && o.path("pid").isIntegralNumber() ? o : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** here: this process runs it; elsewhere: another process does; dead: left running by a process that has ended; finished. */
    String liveness(Session s) {
        if (runner.handles.containsKey(s.id())) return "here";
        if (!s.status().equals(Session.RUNNING) && !s.status().equals(Session.PENDING)) return "finished";
        ObjectNode owner = owner(s.id());
        if (owner != null && owner.path("host").asText().equals(MeasureLock.host())) {
            long pid = owner.get("pid").asLong();
            if (pid == ProcessHandle.current().pid()) return "dead";  // ours, but no longer in the runner
            return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) ? "elsewhere" : "dead";
        }
        MeasureLock ml = new MeasureLock(sessions.root(), s.target() == null ? "" : s.target().path("key").asText(""));
        if (ml.holder().path("session").asText("").equals(s.id()) && ml.busy() != null) return "elsewhere";  // it holds the lock now
        // Started by the desktop app or the command line: each launch ends within its time limit, and every launch writes
        // files in the session folder when it starts; longer than one run's launches since the last write: the process has gone.
        JsonNode cfg = s.config() == null ? Json.object() : s.config();
        int launches = Math.max(1, cfg.path("repetitions").asInt(1)) + cfg.path("warmup_runs").asInt(0) + Math.max(1, s.tools().size());
        double bound = cfg.path("timeout_s").asDouble(3600) * launches + 120;
        return (System.currentTimeMillis() - lastActivity(s.id())) / 1000.0 < bound ? "elsewhere" : "dead";
    }

    long lastActivity(String sid) {
        try (Stream<Path> walk = Files.walk(sessions.path(sid))) {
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

    static RunConfig projectConfig(ObjectNode p) {
        RunConfig cfg = RunConfig.fromJson(p.path("config"));
        cfg.project = p.path("id").asText();
        if (cfg.name.isEmpty() || cfg.name.equals("run")) cfg.name = p.path("name").asText();
        return cfg;
    }

    Target target(String key) {
        Target t = env().target(key);
        if (t == null) throw new AgentError("unknown-target", "No target " + PyFormat.repr(key) + " on this machine.").valid(env().targets().stream().map(Target::key).toList());
        return t;
    }

    List<String> targetsOf(Session s) throws IOException {
        if (!s.children().isEmpty()) {
            LinkedHashSet<String> keys = new LinkedHashSet<>();
            for (Session c : children(s)) keys.add(c.target().path("key").asText(""));
            return new ArrayList<>(keys);
        }
        String key = s.target() == null ? "" : s.target().path("key").asText("");
        return key.isEmpty() ? List.of() : List.of(key);
    }

    void checkReusable(Session s, boolean rerun) {
        if (!s.origin().isEmpty()) {
            throw new AgentError("untrusted-session", s.id() + " was recorded elsewhere (" + s.origin() + "); the agent API does not run other people's commands.")
                    .hint("A person can re-run it with `tornado-perf rerun --trust`.");
        }
        if (!policy.allowRerun) throw new AgentError("policy-denied", "This server does not re-run sessions.");
        boolean appTrace = rerun && s.kind().equals("trace") && !s.config().path("app").asText("").isEmpty() && s.config().path("argv").size() > 0;
        if (!appTrace && (!List.of("run", "comparison", "sweep").contains(s.kind()) || !CODE_MODES.contains(s.config().path("mode").asText("classpath")))) {
            String mode = s.config().path("mode").asText("");
            throw new AgentError("policy-denied", s.id() + " is a " + s.kind() + " (" + (mode.isEmpty() ? "no program" : mode)
                    + "); the agent API re-runs Java programs it launched (run, compare, sweep), not traces or commands.");
        }
        String where = liveness(s);
        if (where.equals("here") || where.equals("elsewhere")) throw new AgentError("not-finished", s.id() + " is still running.").fix("job_status", args("session", s.id()));
    }

    void requireFinished(Session s) {
        String where = liveness(s);
        if (where.equals("here") || where.equals("elsewhere")) {
            throw new AgentError("not-finished", s.id() + " is still running.").fix("job_status", args("session", s.id(), "wait_s", 30));
        }
    }

    static ObjectNode toolOptions(JsonNode options) {
        try {
            return ToolOptions.check(options);
        } catch (IllegalArgumentException e) {
            throw new AgentError("invalid-argument", e.getMessage()).valid(ToolOptions.validOptions());
        }
    }

    /** For recordings of apps and attaches: "" (the host lock) and every device of this machine, which the app may use. */
    List<String> allDevices() {
        List<String> out = new ArrayList<>(List.of(""));
        for (Target x : env().targets()) out.add(x.key());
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
        if (perDevice) for (String d : devices) wanted.add(new MeasureLock(sessions.root(), d).device);
        List<String> running = new ArrayList<>();
        for (String sid : runner.handles.keySet()) {
            try {
                Session other = sessions.get(sid);
                if (!other.parent().isEmpty()) continue;
                if (perDevice && !wanted.contains(new MeasureLock(sessions.root(), other.target() == null ? "" : other.target().path("key").asText("")).device)) continue;
                running.add(sid);
            } catch (IOException e) {
                running.add(sid);
            }
        }
        if (running.isEmpty()) {
            for (String d : perDevice ? devices : List.of("")) {
                ObjectNode holder = new MeasureLock(sessions.root(), d).busy();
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
            if (!who.equals("?")) e.fix("job_status", args("session", who, "wait_s", 30));
            throw e;
        }
    }

    List<String> tools(ObjectNode a, String kind, List<Target> targets) {
        if (a.has("tools") && !a.get("tools").isEmpty()) return Json.strings(a.get("tools"));
        String goal = a.path("goal").asText("");
        if (goal.isEmpty()) return targets.stream().allMatch(t -> t.backend.equals("java")) ? List.of("jfr") : List.of("tornado-profiler");
        if (!goalIds().contains(goal)) throw new AgentError("unknown-goal", "No goal " + PyFormat.repr(goal) + ".").valid(new ArrayList<>(new TreeSet<>(goalIds())));
        Goals.Goal g = Goals.get(goal);
        if (!g.targets().contains("code")) {
            throw new AgentError("unknown-goal", "The goal " + PyFormat.repr(goal) + " is not for programs started here.")
                    .valid(Goals.GOALS.stream().filter(x -> x.targets().contains("code")).map(Goals.Goal::id).toList());
        }
        if (!g.mode().equals(kind) && !(kind.equals("sweep") && g.mode().equals("run"))) { // a sweep runs the goal at every value
            ObjectNode fixArgs = publicArgs(a);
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

    static int launches(RunConfig cfg, List<String> tools, int targets, int values) {
        int extra;
        try {
            extra = Runner.planPasses(tools, cfg.combinePasses).size() - 1;
        } catch (RuntimeException e) {
            extra = 0;
        }
        return (Math.max(Math.max(1, cfg.repetitions), cfg.maxRepetitions) + Math.max(0, cfg.warmupRuns) + Math.max(0, extra)) * targets * values;
    }

    // -- shaping ---------------------------------------------------------------------------------------

    static Set<String> goalIds() {
        Set<String> ids = new LinkedHashSet<>();
        Goals.GOALS.forEach(g -> ids.add(g.id()));
        return ids;
    }

    static boolean truthy(JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode()) return false;
        if (n.isTextual()) return !n.asText().isEmpty();
        if (n.isContainerNode()) return !n.isEmpty();
        if (n.isBoolean()) return n.asBoolean();
        return n.asDouble() != 0;
    }

    static ObjectNode publicArgs(ObjectNode a) {
        ObjectNode o = a.deepCopy();
        o.remove("wait_s");
        o.remove("dry_run");
        return o;
    }

    static RunConfig appConfig(JsonNode app) {
        RunConfig cfg = new RunConfig();
        cfg.name = "agent";
        cfg.workingDir = app.path("cwd").asText("");
        cfg.launcher = app.path("launcher").asText("").isEmpty() ? "tornado" : app.get("launcher").asText();
        if (!app.path("jar").asText("").isEmpty()) {
            cfg.mode = "jar";
            cfg.jar = app.get("jar").asText();
        } else if (!app.path("java_file").asText("").isEmpty()) {
            cfg.mode = "file";
            cfg.javaFile = app.get("java_file").asText();
        } else {
            if (app.path("main_class").asText("").isEmpty()) throw new AgentError("invalid-argument", "app needs main_class with classpath.");
            cfg.classpath = app.path("classpath").asText("");
            cfg.mainClass = app.get("main_class").asText();
        }
        return cfg;
    }

    static ObjectNode program(RunConfig cfg) {
        ObjectNode all = cfg.toJson(), out = Json.object();
        for (String k : List.of("mode", "launcher", "classpath", "main_class", "jar", "java_file", "app_args", "jvm_options", "device_tasks",
                "baseline_args", "working_dir", "repetitions", "max_repetitions", "warmup_runs", "timeout_s")) {
            JsonNode v = all.get(k);
            if (v == null || v.isNull() || (v.isTextual() && v.asText().isEmpty()) || (v.isArray() && v.isEmpty())) continue;
            if (k.equals("max_repetitions") && v.asInt() == 0) continue;
            out.set(k, v);
        }
        return out;
    }

    static Double num(JsonNode n, String f) {
        JsonNode v = n == null ? null : n.get(f);
        return v == null || !v.isNumber() ? null : v.asDouble();
    }

    static Double r(Double x, int digits) {
        if (x == null) return null;
        double f = Math.pow(10, digits);
        return Math.round(x * f) / f;
    }

    /** A sweep value's sessions (for findings and diff) and kernel times per target: with a run goal such as kernels, each value is a full profile. */
    static void sweepPoint(ObjectNode row, List<Session> children, String value) {
        ObjectNode sessionsOut = row.putObject("sessions"), kernel = Json.object();
        for (Session c : children) {
            if (!c.config().path("sweep_value").asText("").equals(value)) continue;
            String key = c.target() == null ? "" : c.target().path("key").asText("");
            sessionsOut.put(key, c.id());
            JsonNode k = c.summaries().path("tornado-profiler").path("metrics").path("kernel_time");
            if (k.isNumber() && k.asDouble() != 0) putNum(kernel, key, ms(k.asDouble()));
        }
        if (!kernel.isEmpty()) row.set("kernel_ms", kernel);
    }

    static Double ms(Double ns) {
        return ns == null || ns == 0 ? null : r(ns / 1e6, 3);
    }

    static void putNum(ObjectNode o, String k, Double v) {
        if (v == null) o.putNull(k); else o.put(k, v);
    }

    static ObjectNode runSummary(Session s) {
        ObjectNode row = Comparison.row(s);
        ObjectNode out = Json.object();
        ObjectNode t = out.putObject("target");
        t.set("key", s.target() == null ? null : s.target().get("key"));
        t.set("label", s.target() == null ? null : s.target().get("label"));
        putNum(out, "wall_time_s", r(s.wallTime(), 4));
        out.put("repetitions", s.wallTimes().size());
        putNum(out, "noise_cv", r(s.wallTimeCv(), 3));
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
            java.util.TreeMap<String, Double> held = new java.util.TreeMap<>();
            gpuState.path("throttled_s").fields().forEachRemaining(f -> { if (f.getValue().asDouble() >= GpuState.THROTTLED_S) held.put(f.getKey(), f.getValue().asDouble()); });
            if (!held.isEmpty()) {
                ObjectNode h = g.putObject("throttled_s");
                List<String> parts = new ArrayList<>();
                held.forEach((k, v) -> {
                    h.put(k, v);
                    parts.add(GpuState.THROTTLE_NAMES.getOrDefault(k, k) + " " + PyFormat.fixed(v, 1) + " s");
                });
                ArrayNode warnings = out.has("warnings") ? (ArrayNode) out.get("warnings") : out.putArray("warnings");
                warnings.add("The GPU was held back while it was busy in this run (" + String.join(", ", parts) + "): kernel times depend on its power and "
                        + "thermal state; compare runs made in the same state.");
            }
        }
        JsonNode pulse = s.summaries() == null ? null : s.summaries().get("tornado-profiler");
        if (pulse != null && pulse.isObject()) {
            JsonNode m = pulse.path("metrics");
            double tg = m.path("task_graph_time").asDouble(0);
            ObjectNode b = out.putObject("breakdown");
            putNum(b, "task_graph_ms", ms(tg));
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
                if (v != 0 && tg != 0) share.put(k, r(v / tg, 3));
            });
            putNum(b, "first_to_warm", r(num(row, "first_to_warm"), 2));
            putNum(b, "energy_j", r(num(m, "energy_j"), 4));
            ArrayNode kernels = b.putArray("kernels");
            List<JsonNode> ks = new ArrayList<>();
            pulse.path("kernels").forEach(ks::add);
            ks.sort(Comparator.comparingDouble(k -> -k.path("time_ns").asDouble(0)));
            for (JsonNode k : ks.subList(0, Math.min(5, ks.size()))) {
                ObjectNode o = kernels.addObject();
                o.set("task", k.get("name"));
                o.set("method", k.get("method"));
                putNum(o, "time_ms", ms(num(k, "time_ns")));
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
        int cutoff = SEVERITY.get(minSeverity);
        List<ObjectNode> items = new ArrayList<>();
        boolean many = advice.path("runs").size() > 1;
        for (JsonNode run : advice.path("runs")) {
            for (JsonNode f : run.path("findings")) {
                if (SEVERITY.getOrDefault(f.path("severity").asText(), 3) > cutoff) continue;
                ObjectNode item = Json.object();
                item.set("id", f.get("id"));
                item.set("severity", f.get("severity"));
                item.set("title", f.get("title"));
                putNum(item, "impact", r(num(f, "impact_share"), 3));
                item.put("fix", clip(f.path("fix").asText(""), 280));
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
        items.sort(Comparator.comparingInt((ObjectNode x) -> SEVERITY.getOrDefault(x.path("severity").asText(), 3))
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
        Double change = wall == null ? null : num(wall, "change");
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
        putNum(out, "wall_change", r(change, 4));
        if (significant == null) out.putNull("significant"); else out.put("significant", significant);
        out.set("test", test);
        ArrayNode metrics = out.putArray("metrics");
        for (JsonNode row : d.path("rows")) {
            ObjectNode m = metrics.addObject();
            m.set("metric", row.get("metric"));
            m.set("unit", row.get("unit"));
            putNum(m, "before", r(num(row, "before"), 4));
            putNum(m, "after", r(num(row, "after"), 4));
            putNum(m, "change", r(num(row, "change"), 4));
            m.set("verdict", row.get("verdict"));
        }
        ArrayNode tasks = out.putArray("tasks");
        for (JsonNode t : d.path("tasks")) {
            if (tasks.size() >= 10) break;
            ObjectNode o = tasks.addObject();
            o.set("task", t.get("task"));
            putNum(o, "change", r(num(t, "change"), 4));
        }
        return out;
    }

    static String clip(String text, int n) {
        text = String.join(" ", text.strip().split("\\s+"));
        return text.length() <= n ? text : text.substring(0, n - 1) + "…";
    }

    // -- arguments --------------------------------------------------------------------------------------

    /** The subset of JSON Schema the tool definitions use, with errors that name the valid values. */
    static void validate(JsonNode value, JsonNode schema, String where) {
        JsonNode type = schema.get("type");
        if (type != null) {
            List<String> types = type.isArray() ? Json.strings(type) : List.of(type.asText());
            boolean ok = types.stream().anyMatch(t -> switch (t) {
                case "object" -> value.isObject();
                case "string" -> value.isTextual();
                case "integer" -> value.isIntegralNumber();
                case "number" -> value.isNumber();
                case "boolean" -> value.isBoolean();
                case "array" -> value.isArray();
                default -> false;
            });
            if (!ok) throw new AgentError("invalid-argument", where + " must be " + String.join(" or ", types) + ".");
        }
        if (schema.has("enum")) {
            List<String> values = Json.strings(schema.get("enum"));
            if (!values.contains(value.asText())) throw new AgentError("invalid-argument", where + " must be one of " + values + ".").valid(values);
        }
        if (value.isNumber()) {
            if (schema.has("minimum") && value.asDouble() < schema.get("minimum").asDouble()) {
                throw new AgentError("invalid-argument", where + " must be at least " + schema.get("minimum").asText() + ".");
            }
            if (schema.has("maximum") && value.asDouble() > schema.get("maximum").asDouble()) {
                throw new AgentError("invalid-argument", where + " must be at most " + schema.get("maximum").asText() + ".");
            }
        }
        if (value.isObject() && schema.has("properties")) {
            JsonNode props = schema.get("properties");
            for (String key : Json.strings(schema.get("required"))) {
                if (!value.has(key)) throw new AgentError("invalid-argument", where + "." + key + " is required.");
            }
            if (schema.has("additionalProperties") && schema.get("additionalProperties").isBoolean() && !schema.get("additionalProperties").asBoolean()) {
                TreeSet<String> unknown = new TreeSet<>();
                value.fieldNames().forEachRemaining(k -> { if (!props.has(k)) unknown.add(k); });
                if (!unknown.isEmpty()) {
                    List<String> valid = new ArrayList<>();
                    props.fieldNames().forEachRemaining(valid::add);
                    valid.sort(null);
                    throw new AgentError("invalid-argument", where + ": unknown argument(s) " + String.join(", ", unknown) + ".").valid(valid);
                }
            }
            value.fields().forEachRemaining(e -> { if (props.has(e.getKey())) validate(e.getValue(), props.get(e.getKey()), where + "." + e.getKey()); });
        }
        if (value.isArray() && schema.has("items")) {
            for (int i = 0; i < value.size(); i++) validate(value.get(i), schema.get("items"), where + "[" + i + "]");
        }
    }

    /** Keep a result under {@code limit} characters of JSON by shortening its longest lists. */
    public static ObjectNode trim(ObjectNode result, int limit) {
        if (Json.compact(result).length() <= limit) return result;
        ObjectNode out = result.deepCopy();
        TreeSet<String> truncated = new TreeSet<>();
        for (int round = 0; round < 40; round++) {
            List<Object[]> lists = new ArrayList<>();
            collect(out, "", lists);
            if (lists.isEmpty()) break;
            Object[] biggest = lists.stream().max(Comparator.comparingInt(x -> (Integer) x[0])).orElseThrow();
            ArrayNode node = (ArrayNode) biggest[2];
            int keep = Math.max(1, node.size() / 2);
            while (node.size() > keep) node.remove(node.size() - 1);
            truncated.add((String) biggest[1]);
            if (Json.compact(out).length() <= limit) break;
        }
        out.set("truncated", Json.toArray(new ArrayList<>(truncated)));
        return out;
    }

    private static void collect(JsonNode node, String path, List<Object[]> lists) {
        if (node.isArray() && node.size() > 1) lists.add(new Object[]{Json.compact(node).length(), path, node});
        if (node.isObject()) node.fields().forEachRemaining(e -> collect(e.getValue(), path.isEmpty() ? e.getKey() : path + "." + e.getKey(), lists));
        if (node.isArray()) for (int i = 0; i < node.size(); i++) collect(node.get(i), path.isEmpty() ? String.valueOf(i) : path + "." + i, lists);
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
