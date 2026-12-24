// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

import uk.ac.manchester.tornado.perf.cli.Report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import uk.ac.manchester.tornado.perf.pulse.Charts;
import uk.ac.manchester.tornado.perf.core.Advisor;
import uk.ac.manchester.tornado.perf.core.Baselines;
import uk.ac.manchester.tornado.perf.core.Command;
import uk.ac.manchester.tornado.perf.core.Commands;
import uk.ac.manchester.tornado.perf.core.Comparison;
import uk.ac.manchester.tornado.perf.core.Correlation;
import uk.ac.manchester.tornado.perf.core.Cleanup;
import uk.ac.manchester.tornado.perf.core.Environment;
import uk.ac.manchester.tornado.perf.core.Goals;
import uk.ac.manchester.tornado.perf.core.Launch;
import uk.ac.manchester.tornado.perf.core.Projects;
import uk.ac.manchester.tornado.perf.core.RunConfig;
import uk.ac.manchester.tornado.perf.core.Runner;
import uk.ac.manchester.tornado.perf.core.Target;
import uk.ac.manchester.tornado.perf.core.Json;
import uk.ac.manchester.tornado.perf.core.Attach;
import uk.ac.manchester.tornado.perf.core.Apps;
import uk.ac.manchester.tornado.perf.core.PyFormat;
import uk.ac.manchester.tornado.perf.core.Sweeps;
import uk.ac.manchester.tornado.perf.core.Trace;
import uk.ac.manchester.tornado.perf.core.Session;
import uk.ac.manchester.tornado.perf.core.SessionStore;
import uk.ac.manchester.tornado.perf.core.Settings;
import uk.ac.manchester.tornado.perf.core.Tools;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The bridge API: the methods app.js calls, with their JSON results. An unknown method answers with an error the
 * page shows as a message.
 */
public final class Api {
    /** Native dialogs and opening files; the system's own programs in the app (NativeDesktop), stand-ins in tests. */
    public interface Desktop {
        String choosePath(String kind, String title);

        void open(Path path);
    }

    @FunctionalInterface
    interface Method {
        Object call(JsonNode args) throws Exception;
    }

    private final Path settingsFile;
    private final Settings settings;
    private volatile SessionStore store;
    private volatile Environment env;
    private final Desktop desktop;
    private final Map<String, Method> methods = new LinkedHashMap<>();
    private final Runner runner;
    private volatile Projects projects;
    private final Set<String> running;
    private final Map<String, ObjectNode> jobs = new java.util.concurrent.ConcurrentHashMap<>();

    private String remoteCommand() {
        return settings.remoteCommand == null || settings.remoteCommand.isEmpty() ? "tornado-perf" : settings.remoteCommand;
    }

    public Api(Path settingsFile, Desktop desktop) {
        this.settingsFile = settingsFile;
        this.settings = Settings.load(settingsFile);
        this.store = new SessionStore(settings.sessionsPath());
        this.desktop = desktop;
        this.runner = new Runner(store);
        this.projects = new Projects(settings.projectsPath());
        this.running = runner.handles.keySet();  // one Runner for the app's lifetime: it knows the runs in progress
        uk.ac.manchester.tornado.perf.core.Summaries.register();
        register();
    }

    public SessionStore store() { return store; }

    /** Adds a bridge method (the window adds its menus). */
    void method(String name, Method m) { methods.put(name, m); }

    public Set<String> ported() { return methods.keySet(); }

    /** Run a bridge method; errors become {"error": message}. */
    public JsonNode invoke(String name, JsonNode args) {
        Method m = methods.get(name);
        if (m == null) return error("Unknown bridge method '" + name + "'.");
        try {
            Object out = m.call(args == null || !args.isArray() ? Json.array() : args);
            return out instanceof JsonNode n ? n : Json.MAPPER.valueToTree(out);
        } catch (Exception e) {
            if (!(e instanceof IllegalArgumentException)) e.printStackTrace(); // a refused input is expected: only its message
            String msg = e.getMessage();
            return error(msg == null || msg.isBlank() ? e.getClass().getSimpleName() : msg);
        }
    }

    static ObjectNode error(String message) {
        ObjectNode o = Json.object();
        o.put("error", message);
        return o;
    }

    /**
     * The settings with their JDK home as the JDK folder (with bin/java); a folder that is no JDK is refused, since
     * TornadoVM would then pick a Java of its own. Empty: use JAVA_HOME / the java on PATH.
     */
    static JsonNode checkedJavaHome(JsonNode data) {
        return checkedJavaHome(data, "");
    }

    /** Only a changed value is checked: a saved JDK home that stopped being a JDK must not block saving other settings. */
    static JsonNode checkedJavaHome(JsonNode data, String saved) {
        String given = data == null ? "" : data.path("java_home").asText("").strip();
        if (given.isEmpty() || given.equals(saved == null ? "" : saved.strip())) return data;
        if (given.startsWith("~")) given = System.getProperty("user.home") + given.substring(1);
        String home = uk.ac.manchester.tornado.perf.core.Probes.jdkHome(given);
        if (home.isEmpty()) {
            throw new IllegalArgumentException("JDK home: " + given + " is not a JDK (it has no bin/java). Choose the JDK folder, the one "
                    + "with bin/ inside, or leave it empty to use JAVA_HOME.");
        }
        return ((ObjectNode) data.deepCopy()).put("java_home", home);
    }

    static ObjectNode ok() {
        ObjectNode o = Json.object();
        o.put("ok", true);
        return o;
    }

    private static String arg(JsonNode args, int i, String fallback) {
        JsonNode n = args.get(i);
        return n == null || n.isNull() ? fallback : n.asText(fallback);
    }

    private static boolean flag(JsonNode args, int i) {
        JsonNode n = args.get(i);
        return n != null && (n.asBoolean(false) || "true".equals(n.asText()));
    }

    private static List<String> list(JsonNode args, int i) { return Json.strings(args.get(i)); }

    synchronized Environment environment(boolean refresh) {
        if (env == null || refresh) env = Environment.discover(settings);
        return env;
    }

    private void register() {
        // -- system and settings ------------------------------------------------------------------
        methods.put("get_system", a -> {
            Environment e = environment(flag(a, 0));
            ObjectNode o = Json.object();
            o.set("environment", e.toJson());
            o.set("tools", e.availability());
            ObjectNode names = o.putObject("tool_names");
            Tools.names().forEach(names::put);
            o.set("kernel_time_tools", Json.toArray(uk.ac.manchester.tornado.perf.core.ToolInfo.kernelTimeTools()));
            ObjectNode manual = o.putObject("manual");
            uk.ac.manchester.tornado.perf.core.Adapters.ALL.values().stream().filter(x -> x.manualCapture())
                    .forEach(x -> manual.set(x.id(), Json.toArray(x.instructions(null))));
            return o;
        });
        methods.put("get_settings", a -> {
            ObjectNode o = Json.object();
            o.set("settings", settings.toJson());
            ArrayNode tools = o.putArray("tools");
            Tools.names().forEach((id, name) -> { if (!Tools.BUILTIN.containsKey(id)) tools.addObject().put("id", id).put("name", name); });
            return o;
        });
        methods.put("save_settings", a -> {
            Path oldRoot = settings.sessionsPath();
            String oldDir = settings.sessionsDir;
            settings.update(checkedJavaHome(a.get(0), settings.javaHome));
            if (!settings.sessionsPath().equals(oldRoot) && !running.isEmpty()) {
                settings.sessionsDir = oldDir;
                throw new IllegalArgumentException("A run is in progress: change the sessions folder after it has finished.");
            }
            settings.save(settingsFile);
            projects = new Projects(settings.projectsPath());
            if (!settings.sessionsPath().equals(oldRoot)) {
                store = new SessionStore(settings.sessionsPath());
                runner.store = store;
            }
            return methods.get("get_system").call(Json.array().add(true));
        });
        methods.put("choose_path", a -> {
            ObjectNode o = Json.object();
            o.put("path", desktop == null ? "" : desktop.choosePath(arg(a, 0, "file"), arg(a, 1, "")));
            return o;
        });
        methods.put("open_path", a -> {
            desktop.open(Path.of(arg(a, 0, "")));
            return ok();
        });
        methods.put("examples", a -> {
            Path ex = WebAssets.examples();
            ObjectNode o = Json.object();
            o.put("profile", ex.resolve("sample-profile.json").toString()).put("bytecodes", ex.resolve("sample-bytecodes.log").toString())
                    .put("matmul", ex.resolve("MatMul.java").toString());
            return o;
        });

        // -- sessions -----------------------------------------------------------------------------
        methods.put("list_sessions", a -> {
            ObjectNode o = Json.object();
            ArrayNode out = o.putArray("sessions");
            for (Session s : store.list()) {
                ObjectNode r = out.addObject();
                r.put("id", s.id()).put("name", s.name()).put("kind", s.kind()).put("status", s.status())
                        .put("created", s.created()).put("target", Json.text(s.target(), "label"));
                r.set("tools", Json.toArray(s.tools()));
                r.put("parent", s.parent()).put("project", s.project()).put("is_baseline", Baselines.isBaseline(store, s));
                Double w = s.wallTime();
                if (w == null) r.putNull("wall_time_s"); else r.put("wall_time_s", w);
            }
            o.put("folder", store.root().toString());
            return o;
        });
        methods.put("get_session", a -> {
            String id = arg(a, 0, "");
            Session s = store.get(id);
            ObjectNode o = Json.object();
            o.set("session", s.json());
            o.put("folder", store.path(id).toString());
            o.set("correlation", Correlation.correlate(s));
            ObjectNode figures = o.putObject("figures");
            o.set("log_tail", Json.toArray(logTail(store.path(id).resolve("pass-1").resolve("stdout.log"))));
            for (JsonNode art : s.artifacts()) {
                if (art.path("tool").asText().equals("async-profiler") && art.path("kind").asText().equals("flamegraph")) {
                    String collapsed = new String(Files.readAllBytes(store.path(id).resolve(art.path("path").asText())), StandardCharsets.UTF_8);
                    figures.set("flame", Charts.themed(Charts.icicle(collapsed, 3000), arg(a, 1, "light")));
                    break;
                }
            }
            return o;
        });
        methods.put("delete_session", a -> deleteSessions(List.of(arg(a, 0, ""))));
        methods.put("delete_sessions", a -> deleteSessions(list(a, 0)));
        methods.put("cleanup_plan", a -> {
            String days = arg(a, 2, "");
            return Cleanup.plan(store, list(a, 0), flag(a, 1), days.isEmpty() || days.equals("null") ? null : Double.valueOf(days),
                    running).toJson();
        });
        methods.put("export_session", a -> {
            List<String> notes = new ArrayList<>();
            Path dest = store.exportZip(arg(a, 0, ""), Path.of(arg(a, 1, "")), environment(false).jdk.jfr(), notes);
            ObjectNode o = Json.object();
            o.put("path", dest.toString());
            o.set("notes", Json.toArray(notes));
            return o;
        });
        methods.put("import_into_session", a -> {
            Path path = Path.of(arg(a, 0, ""));
            ObjectNode o = Json.object();
            if (path.getFileName().toString().toLowerCase().endsWith(".zip")) {
                o.put("session", store.importZip(path, false).id());
            } else {
                o.put("session", store.importFile(path, arg(a, 1, ""), arg(a, 2, "")).id());
            }
            return o;
        });
        methods.put("set_baseline", a -> {
            Baselines.set(store, arg(a, 0, ""));
            return ok();
        });
        methods.put("clear_baseline", a -> {
            Baselines.clear(store, arg(a, 0, ""));
            return ok();
        });

        // -- not ported yet, but the pages that list them must open ----------------------------------
        // -- My apps ------------------------------------------------------------------------------------
        methods.put("list_apps", a -> {
            JsonNode saved = appValues();
            List<Session> sessions = store.list().stream().filter(s -> s.project().startsWith("app:") && s.parent().isEmpty()).toList();
            ObjectNode o = Json.object();
            ArrayNode out = o.putArray("apps");
            for (Apps.Recipe recipe : Apps.loadRecipes(store.root()).values()) {
                Map<String, String> values = Apps.resolve(recipe, saved.get(recipe.id()));
                List<Session> mine = sessions.stream().filter(s -> s.project().equals("app:" + recipe.id())).toList();
                ObjectNode r = recipe.toJson(values);
                r.set("problems", Json.toArray(Apps.check(recipe, values)));
                ObjectNode choices = r.putObject("choices");
                for (JsonNode st : recipe.settings()) {
                    if (st.path("kind").asText().equals("file")) choices.set(st.path("id").asText(), Json.toArray(Apps.choices(st)));
                }
                r.put("recordings", mine.size()).put("last", mine.isEmpty() ? "" : mine.get(0).created());
                out.add(r);
            }
            return o;
        });
        methods.put("save_app_values", a -> {
            saveAppValues(arg(a, 0, ""), a.path(1));
            return ok();
        });
        methods.put("record_app", a -> {
            String id = arg(a, 0, "");
            Map<String, Apps.Recipe> recipes = Apps.loadRecipes(store.root());
            if (!recipes.containsKey(id)) throw new IllegalArgumentException("Unknown app " + PyFormat.repr(id));
            saveAppValues(id, a.path(2));
            Environment e = environment(false);
            ObjectNode cfg = Apps.traceConfig(recipes.get(id), arg(a, 1, ""), a.path(2), e, "", System.getenv());
            Session s = Trace.start(runner, e, Trace.Config.fromJson(cfg), false);
            ObjectNode o = Json.object();
            o.put("session", s.id()).put("kind", s.kind());
            return o;
        });
        methods.put("app_view", a -> {
            Session session = store.get(arg(a, 0, ""));
            JsonNode app = session.summaries().path("app").isObject() ? session.summaries().get("app") : Json.object();
            ObjectNode figures = Json.object();
            JsonNode steps = app.path("steps").path("steps");
            if (steps.isArray() && !steps.isEmpty()) figures.set("steps", stepsFigure(app.path("steps").path("unit").asText("step"), steps, arg(a, 1, "light")));
            ObjectNode o = Json.object();
            o.set("app", app);
            ObjectNode sj = o.putObject("session");
            sj.put("id", session.id()).put("name", session.name()).put("status", session.status());
            sj.set("target", session.target());
            sj.put("message", session.message());
            boolean bytecodes = false, profile = false;
            for (JsonNode art : session.artifacts()) {
                bytecodes |= Json.text(art, "kind").equals("bytecodes");
                profile |= Json.text(art, "kind").equals("profile");
            }
            sj.put("has_bytecodes", bytecodes).put("has_profile", profile);
            o.set("figures", figures);
            return o;
        });
        // -- projects -------------------------------------------------------------------------------
        methods.put("list_projects", a -> {
            ObjectNode o = Json.object();
            ArrayNode out = o.putArray("projects");
            projects.list().forEach(out::add);
            return o;
        });
        methods.put("get_project", a -> {
            String id = arg(a, 0, "");
            ObjectNode o = Json.object();
            o.set("project", projects.get(id));
            o.set("history", Projects.historyJson(projects.history(id, store)));
            return o;
        });
        methods.put("create_project", a -> {
            ObjectNode p = Projects.detect(Path.of(arg(a, 0, "")), true);
            String name = arg(a, 1, "");
            if (!name.isEmpty()) p.put("name", name);
            ObjectNode o = Json.object();
            o.set("project", projects.save(p));
            return o;
        });
        methods.put("save_project", a -> {
            if (!a.path(0).isObject()) throw new IllegalArgumentException("No project to save.");
            ObjectNode o = Json.object();
            o.set("project", projects.save((ObjectNode) a.get(0).deepCopy()));
            return o;
        });
        methods.put("delete_project", a -> {
            projects.delete(arg(a, 0, ""));
            return ok();
        });
        methods.put("create_example_project", a -> createExampleProject());
        methods.put("get_goals", a -> {
            Environment e = environment(false);
            ObjectNode o = Json.object();
            ArrayNode goals = o.putArray("goals");
            for (Goals.Goal g : Goals.GOALS) {
                ObjectNode j = g.toJson();
                j.setAll(Goals.availability(g.id(), e));
                goals.add(j);
            }
            return o;
        });
        methods.put("goal_tools", a -> {
            Environment e = environment(false);
            List<Target> targets = new ArrayList<>();
            for (String k : list(a, 2)) { Target t = e.target(k); if (t != null) targets.add(t); }
            ObjectNode o = Json.object();
            o.set("tools", Json.toArray(Goals.tools(arg(a, 0, "quick"), arg(a, 1, "code"), e, targets, null)));
            return o;
        });

        // -- runs ---------------------------------------------------------------------------------
        methods.put("start_run", a -> {
            Environment e = environment(false);
            RunConfig cfg = RunConfig.fromJson(a.get(0));
            List<Target> targets = new ArrayList<>();
            for (String k : list(a, 1)) targets.add(e.target(k));
            if (targets.isEmpty() || targets.contains(null)) throw new IllegalArgumentException("Choose at least one valid target.");
            Session s = targets.size() == 1 ? runner.start(e, cfg, targets.get(0), list(a, 2), false)
                    : runner.startComparison(e, cfg, targets, list(a, 2), false);
            ObjectNode o = Json.object();
            o.put("session", s.id()).put("kind", s.kind());
            return o;
        });
        methods.put("run_status", a -> {
            String id = arg(a, 0, "");
            // the handle first: a run that ends in between is then reported as running once more, never as ended with its old state
            Runner.Handle h = runner.handles.get(id);
            Session s = store.get(id);
            List<String> log = h == null ? List.of() : (h.child() != null ? h.child().tail(200) : h.tail(200));
            if (h == null && !s.project().isEmpty()) learn(s);
            ObjectNode o = Json.object();
            o.set("session", s.json());
            o.put("running", h != null);
            ArrayNode lines = o.putArray("log");
            log.forEach(l -> lines.add(uk.ac.manchester.tornado.perf.core.Devices.stripAnsi(l)));
            ArrayNode children = o.putArray("children");
            for (String c : store.validIds(s.children())) {
                try { children.add(store.get(c).json()); } catch (IOException ignored) { /* removed meanwhile */ }
            }
            return o;
        });
        // reports and vendor tools
        methods.put("save_report", a -> {
            String dest = arg(a, 1, "");
            if (dest.isEmpty()) throw new IllegalArgumentException("Choose where to save the report.");
            Files.writeString(Path.of(dest), Report.renderSession(store, arg(a, 0, ""), null));
            ObjectNode o = Json.object();
            o.put("path", dest);
            return o;
        });
        methods.put("open_artifact", a -> {
            Path dir = store.path(arg(a, 0, "")).toAbsolutePath().normalize();
            Path path = dir.resolve(arg(a, 1, "")).toAbsolutePath().normalize();
            if (!path.startsWith(dir) || path.equals(dir)) throw new IllegalArgumentException("Artifact is outside the session folder");
            String tool = arg(a, 2, "");
            Tools.Status status = environment(false).tools.get(tool);
            List<String> command = nativeCommand(tool, path, status != null ? status.path : "");
            ObjectNode o = Json.object();
            o.put("ok", true);
            if (!command.isEmpty()) {
                try {
                    spawn(command);
                    return o.put("how", command.get(0));
                } catch (IOException e) {
                    // fall back to the OS default application
                }
            }
            desktop.open(path);
            return o.put("how", "default application");
        });
        methods.put("launch_tool_gui", a -> {
            String tool = arg(a, 0, "");
            Tools.Status status = environment(false).tools.get(tool);
            if (status == null || !status.installed) throw new IllegalArgumentException("Tool not installed");
            Path exe = Path.of(status.path);
            String gui = GUIS.get(tool);
            Path candidate = gui != null ? exe.resolveSibling(gui + (Command.IS_WINDOWS ? ".exe" : "")) : exe;
            spawn(List.of((Files.exists(candidate) ? candidate : exe).toString()));
            return ok();
        });

        // GPU servers: ssh with the user's own configuration and keys
        methods.put("start_remote", a -> {
            String host = arg(a, 0, "");
            if (!settings.remoteHosts.contains(host)) throw new IllegalArgumentException(host + " is not one of the GPU servers in Settings.");
            List<String> args = list(a, 1);
            String job;
            ObjectNode state = Json.object();
            state.put("running", true).put("session", "").put("error", "");
            synchronized (jobs) {
                job = "job-" + (jobs.size() + 1);
                jobs.put(job, state);
            }
            Thread t = new Thread(() -> {
                try {
                    Session s = (Session) uk.ac.manchester.tornado.perf.core.Remote.remoteSession(host, args, store, remoteCommand())[0];
                    synchronized (state) { state.put("session", s.id()); }
                } catch (Exception e) {  // shown in the UI
                    synchronized (state) { state.put("error", e.getMessage() == null ? e.toString() : e.getMessage()); }
                } finally {
                    synchronized (state) { state.put("running", false); }
                }
            }, "remote-" + job);
            t.setDaemon(true);
            t.start();
            return Json.object().put("job", job);
        });
        methods.put("job_status", a -> {
            ObjectNode state = jobs.get(arg(a, 0, ""));
            if (state == null) throw new IllegalArgumentException("Unknown job");
            synchronized (state) { return state.deepCopy(); }
        });
        methods.put("remote_list", a -> {
            String host = arg(a, 0, "");
            ObjectNode o = Json.object();
            o.put("host", host);
            o.set("sessions", uk.ac.manchester.tornado.perf.core.Remote.listRemote(host, remoteCommand()));
            return o;
        });
        methods.put("remote_fetch", a -> {
            Session s = uk.ac.manchester.tornado.perf.core.Remote.fetchById(arg(a, 0, ""), arg(a, 1, ""), store, remoteCommand());
            return Json.object().put("session", s.id());
        });

        // sweeps
        methods.put("start_sweep", a -> {
            Environment e = environment(false);
            List<Target> targets = new ArrayList<>();
            for (String k : list(a, 1)) targets.add(e.target(k));
            if (targets.isEmpty() || targets.contains(null)) throw new IllegalArgumentException("Choose at least one valid target.");
            Session s = Sweeps.start(runner, e, RunConfig.fromJson(a.get(0)), targets, list(a, 2), Sweeps.Spec.fromJson(a.path(3)), false);
            ObjectNode o = Json.object();
            o.put("session", s.id()).put("kind", s.kind());
            return o;
        });
        methods.put("get_sweep", a -> {
            Session parent = store.get(arg(a, 0, ""));
            List<Session> children = new ArrayList<>();
            for (String c : store.validIds(parent.children())) children.add(store.get(c));
            ObjectNode result = Sweeps.result(parent, children);
            String param = result.get("spec").get("parameter").asText();
            ObjectNode fig = Json.object();
            ArrayNode data = fig.putArray("data");
            for (JsonNode t : result.get("targets")) {
                ObjectNode tr = data.addObject();
                tr.put("type", "scatter").put("name", t.get("label").asText()).put("mode", "lines+markers");
                tr.set("x", result.get("values"));
                ArrayNode y = tr.putArray("y");
                for (JsonNode r : result.get("rows")) y.add(r.get("times").get(t.get("key").asText()));
                tr.putObject("line").put("width", 2);
                tr.putObject("marker").put("size", 8);
                tr.put("hovertemplate", "%{x}: %{y:.3f} s<extra>" + t.get("label").asText() + "</extra>");
            }
            ObjectNode layout = fig.putObject("layout");
            layout.putObject("title").put("text", "Wall time by " + param + " (s)");
            ObjectNode x = layout.putObject("xaxis");
            x.putObject("title").put("text", param);
            x.put("type", "category");
            layout.putObject("yaxis").putObject("title").put("text", "seconds");
            layout.put("hovermode", "x unified");
            result.set("figure", uk.ac.manchester.tornado.perf.pulse.Charts.themed(fig, arg(a, 1, "light")));
            result.set("session", parent.json());
            return result;
        });
        // traces, collect, attach
        methods.put("start_trace", a -> {
            Session s = Trace.start(runner, environment(false), Trace.Config.fromJson(a.get(0)), false);
            ObjectNode o = Json.object();
            o.put("session", s.id()).put("kind", s.kind());
            return o;
        });
        methods.put("stop_trace", a -> Json.object().put("ok", Trace.stop(runner, a.path(0).asText())));
        methods.put("prepare_collect", a -> {
            Object[] r = Trace.prepareCollect(runner, environment(false), a.path(0).asText(""), list(a, 1));
            ObjectNode o = Json.object();
            o.put("session", ((Session) r[0]).id());
            o.set("instructions", (ObjectNode) r[1]);
            return o;
        });
        methods.put("finish_collect", a -> {
            Session s = Trace.finishCollect(runner, environment(false), a.path(0).asText());
            ObjectNode o = Json.object();
            o.put("session", s.id()).put("status", s.status()).put("message", s.message());
            return o;
        });
        methods.put("list_jvms", a -> {
            ObjectNode o = Json.object();
            ArrayNode jvms = o.putArray("jvms");
            Attach.listJvms(environment(false)).forEach(j -> jvms.add(j.toJson()));
            return o;
        });
        methods.put("jvm_command", a -> Attach.jvmCommand(environment(false), a.path(0).asLong()));
        methods.put("start_attach", a -> {
            Session s = Attach.start(runner, environment(false), a.path(0).asLong(), a.path(1).asText(""), list(a, 2),
                    a.path(3).asDouble(30), "", false);
            ObjectNode o = Json.object();
            o.put("session", s.id()).put("kind", s.kind());
            return o;
        });
        methods.put("cancel_run", a -> {
            runner.cancel(arg(a, 0, ""));
            return ok();
        });
        methods.put("rerun", a -> {
            try {
                Session s = runner.rerun(environment(false), arg(a, 0, ""), a.get(1), flag(a, 2));
                ObjectNode o = Json.object();
                o.put("session", s.id()).put("kind", s.kind());
                return o;
            } catch (Runner.UntrustedRerun e) {
                ObjectNode o = Json.object();
                o.set("confirm", e.preview);
                return o;
            }
        });

        // "Copy as command": the tornado-perf command for a New profile form (also used for GPU servers)
        methods.put("profile_command", a -> {
            String kind = arg(a, 0, "");
            JsonNode payload = a.path(1);
            String host = Json.text(payload, "host"), goal = Json.text(payload, "goal");
            List<String> args;
            switch (kind) {
                case "code" -> {
                    ObjectNode cfg = payload.path("cfg").isObject() ? ((ObjectNode) payload.get("cfg")).deepCopy() : Json.object();
                    if (!host.isEmpty() && !Json.text(cfg, "project").isEmpty()) cfg.put("project", "");  // projects live on this machine
                    String mode = Json.text(payload, "mode");
                    args = Commands.codeArgs(mode.isEmpty() ? "run" : mode, cfg, Json.strings(payload.get("targets")), goal,
                            payload.has("tools") && !payload.get("tools").isNull() ? Json.strings(payload.get("tools")) : null,
                            payload.has("sweep") && !payload.get("sweep").isNull() ? payload.get("sweep") : null);
                }
                case "app" -> args = Commands.appArgs(payload.path("trace"), goal,
                        payload.has("sources") && !payload.get("sources").isNull() ? Json.strings(payload.get("sources")) : null);
                case "jvm" -> args = Commands.jvmArgs(payload.path("pid").asLong(), goal,
                        payload.has("tools") && !payload.get("tools").isNull() ? Json.strings(payload.get("tools")) : null,
                        payload.path("duration").asDouble(30) == 0 ? 30 : payload.path("duration").asDouble(30));
                default -> throw new IllegalArgumentException("Unknown target kind '" + kind + "'");
            }
            ObjectNode o = Json.object();
            o.set("args", Json.toArray(args));
            o.put("command", Commands.commandLine(args, host, Command.IS_WINDOWS));
            return o;
        });

        // -- findings, before/after, comparison ---------------------------------------------------
        methods.put("advise", a -> Advisor.adviseSession(store, arg(a, 0, ""), null));
        methods.put("get_diff", a -> {
            Session after = store.get(arg(a, 0, ""));
            String beforeId = arg(a, 1, "");
            Session before;
            String against;
            if (!beforeId.isEmpty()) {
                before = store.get(beforeId);
                against = "chosen";
            } else {
                Object[] ref = Baselines.referenceFor(store, after);
                before = (Session) ref[0];
                against = (String) ref[1];
            }
            ObjectNode o = Json.object();
            if (before == null) {
                o.putNull("diff");
                return o;
            }
            o.set("diff", Comparison.diff(before, after));
            o.put("against", against);
            o.putObject("before").put("id", before.id()).put("created", before.created()).put("name", before.name());
            return o;
        });
        methods.put("get_comparison", a -> {
            List<String> ids = list(a, 0);
            List<Session> sessions = new ArrayList<>();
            for (String id : ids) {
                Session s = store.get(id);
                if (s.kind().equals("comparison")) for (String c : store.validIds(s.children())) sessions.add(store.get(c));
                else sessions.add(s);
            }
            ObjectNode result = Comparison.compare(sessions);
            result.set("figures", comparisonFigures(result.get("rows"), arg(a, 1, "light")));
            if (ids.size() == 1) {
                ObjectNode advice = Advisor.adviseSession(store, ids.get(0), null);
                result.set("advice", advice);
                result.set("hints", Comparison.dropCovered(result.get("hints"), advice));
            }
            return result;
        });

        // TornadoPulse
        methods.put("pulse_view", a -> Pulse.view(this, a));
        methods.put("pulse_csv", a -> Pulse.csv(this, a));
        methods.put("viz_view", a -> Viz.view(this, a));
    }

    /** A finished run teaches its project the TornadoVM task names (for "Tasks to place on the device"). */
    private void learn(Session s) {
        try {
            projects.learnTasks(s.project(), s);
            for (String c : store.validIds(s.children())) projects.learnTasks(s.project(), store.get(c));
        } catch (IOException | IllegalArgumentException ignored) {
            uk.ac.manchester.tornado.perf.core.Log.swallowed(ignored);
            // traces group by name, not by a saved project
        }
    }

    /**
     * Copy MatMul.java to the user's data folder and create a project that runs it. The file is
     * compiled before each run for the Java that runs it (TornadoVM's JDK can be older than the one
     * in Settings) and only when something changed; it is tried once here.
     */
    private ObjectNode createExampleProject() throws IOException {
        Environment e = environment(false);
        Path dest = settings.projectsPath().getParent().resolve("examples").resolve("matmul");
        Files.createDirectories(dest);
        Path src = dest.resolve("MatMul.java");
        Files.copy(WebAssets.examples().resolve("MatMul.java"), src, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        RunConfig cfg = new RunConfig();
        cfg.name = "MatMul example";
        cfg.mode = "file";
        cfg.javaFile = src.toString();
        cfg.appArgs = new ArrayList<>(List.of("1024", "20"));
        cfg.deviceTasks = List.of("s0.t0");
        cfg.baselineArgs = List.of("--sequential");
        cfg.repetitions = 3;
        cfg.warmupRuns = 1;
        cfg.workingDir = dest.toString();
        String note;
        try {
            Launch.prepareJavaFile(cfg, e);
            note = "MatMul.java compiles; it is compiled for the Java that runs it before each run.";
        } catch (IllegalArgumentException ex) {
            note = "MatMul.java does not compile yet: " + ex.getMessage();
        }
        ObjectNode p = Json.object();
        p.put("id", "").put("name", "MatMul example").put("source", "manual").put("folder", dest.toString()).put("created", "");
        p.set("config", cfg.toJson());
        p.set("main_classes", Json.toArray(List.of("MatMul")));
        p.set("known_tasks", Json.toArray(List.of("s0.t0")));
        p.set("notes", Json.toArray(List.of(note)));
        ObjectNode o = Json.object();
        o.set("project", projects.save(p));
        return o;
    }

    /** The Compare page's charts: TornadoVM time per component (stacked) and wall time with the speedup. */
    static ObjectNode comparisonFigures(JsonNode rows, String theme) {
        List<String> labels = new ArrayList<>();
        rows.forEach(r -> labels.add(Json.text(r, "label")));
        ObjectNode breakdown = Json.object();
        ArrayNode data = breakdown.putArray("data");
        String[][] parts = {{"kernel_time_ns", "Kernel"}, {"copy_in_time_ns", "Copy-In"}, {"copy_out_time_ns", "Copy-Out"},
                {"dispatch_time_ns", "Dispatch"}, {"compile_time_ns", "Compilation"}, {"other_time_ns", "Other TornadoVM"}};
        for (int i = 0; i < parts.length; i++) {
            ObjectNode t = data.addObject();
            t.put("type", "bar").put("name", parts[i][1]);
            t.set("x", Json.toArray(labels));
            ArrayNode y = t.putArray("y");
            for (JsonNode r : rows) y.add(r.path(parts[i][0]).asDouble(0) / 1e6);
            t.putObject("marker").put("color", uk.ac.manchester.tornado.perf.pulse.Charts.COLORWAY.get(i));
        }
        ObjectNode l = breakdown.putObject("layout");
        l.put("barmode", "stack");
        l.putObject("title").put("text", "TornadoVM time (ms)");
        l.putObject("yaxis").putObject("title").put("text", "ms");
        ObjectNode wall = Json.object();
        ObjectNode bar = wall.putArray("data").addObject();
        bar.put("type", "bar");
        bar.set("x", Json.toArray(labels));
        ArrayNode y = bar.putArray("y"), text = bar.putArray("text");
        for (JsonNode r : rows) {
            y.add(r.path("wall_time_s").asDouble(0));
            text.add(r.path("speedup").isNumber() ? uk.ac.manchester.tornado.perf.core.PyFormat.fixed(r.get("speedup").asDouble(), 2) + "x" : "");
        }
        bar.put("textposition", "outside");
        bar.putObject("marker").put("color", uk.ac.manchester.tornado.perf.pulse.Charts.COLORWAY.get(0));
        ObjectNode wl = wall.putObject("layout");
        wl.putObject("title").put("text", "Wall time (s), label = speedup vs. Java");
        wl.putObject("yaxis").putObject("title").put("text", "s");
        ObjectNode figs = Json.object();
        figs.set("breakdown", uk.ac.manchester.tornado.perf.pulse.Charts.themed(breakdown, theme));
        figs.set("wall", uk.ac.manchester.tornado.perf.pulse.Charts.themed(wall, theme));
        return figs;
    }

    private ObjectNode deleteSessions(List<String> ids) throws IOException {
        if (ids.isEmpty()) throw new IllegalArgumentException("Nothing selected.");
        Cleanup.Plan plan = Cleanup.plan(store, ids, false, null, running);
        ObjectNode done = Cleanup.apply(store, plan);
        done.put("ok", true);
        return done;
    }

    static List<String> logTail(Path log) {
        if (!Files.isRegularFile(log)) return List.of();
        try (RandomAccessFile f = new RandomAccessFile(log.toFile(), "r")) {
            long start = Math.max(0, f.length() - 20_000);
            f.seek(start);
            byte[] data = new byte[(int) (f.length() - start)];
            f.readFully(data);
            String[] lines = uk.ac.manchester.tornado.perf.core.Devices.stripAnsi(new String(data, StandardCharsets.UTF_8)).split("\\R");
            return List.of(lines).subList(Math.max(0, lines.length - 60), lines.length);
        } catch (IOException e) {
            return List.of();
        }
    }

    private static final Map<String, String> GUIS = Map.of("rgp", "RadeonDeveloperPanel", "nsight-systems", "nsys-ui", "vtune", "vtune-gui",
            "uprof", "AMDuProf");

    /** The command that opens an artifact in the vendor GUI (empty if not applicable); as the adapters' native_command. */
    static List<String> nativeCommand(String tool, Path path, String toolPath) {
        String p = path.toString();
        return switch (tool) {
            case "jfr" -> List.of("jmc", p);
            case "nsight-systems" -> List.of(toolPath.isEmpty() ? "nsys-ui" : Path.of(toolPath).resolveSibling("nsys-ui").toString(), p);
            case "vtune" -> List.of(toolPath.isEmpty() ? "vtune-gui" : Path.of(toolPath).resolveSibling("vtune-gui").toString(), p);
            case "rgp" -> List.of(toolPath.isEmpty() ? "RadeonGPUProfiler" : toolPath, p);
            default -> List.of();
        };
    }

    /** Start a GUI program and leave it running on its own. */
    private static void spawn(List<String> command) throws IOException {
        new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD)
                .redirectInput(ProcessBuilder.Redirect.PIPE).start().getOutputStream().close();
    }

    private Path appValuesFile() {
        return store.root().getParent().resolve("apps.json");
    }

    private JsonNode appValues() {
        try {
            JsonNode n = Json.MAPPER.readTree(Files.readString(appValuesFile()));
            return n != null && n.isObject() ? n : Json.object();
        } catch (IOException | RuntimeException e) {
            return Json.object();
        }
    }

    private synchronized void saveAppValues(String appId, JsonNode values) throws IOException {
        ObjectNode data = (ObjectNode) appValues();
        ObjectNode mine = data.putObject(appId);
        if (values != null && values.isObject()) values.fields().forEachRemaining(e -> mine.put(e.getKey(), e.getValue().isTextual()
                ? e.getValue().asText() : e.getValue().isNull() ? "None" : e.getValue().isBoolean() ? (e.getValue().asBoolean() ? "True" : "False")
                : e.getValue().toString()));
        Files.createDirectories(appValuesFile().getParent());
        Files.writeString(appValuesFile(), Json.pretty(data));
    }

    /** Device time per step (token), stacked by component, with the phases marked. */
    static ObjectNode stepsFigure(String unit, JsonNode steps, String theme) {
        ObjectNode fig = Json.object();
        ArrayNode data = fig.putArray("data");
        String[][] parts = {{"kernel_ns", "Kernels"}, {"copy_in_ns", "Copy-in"}, {"copy_out_ns", "Copy-out"}, {"dispatch_ns", "Dispatch"}};
        for (String[] p : parts) {
            ObjectNode bar = data.addObject().put("type", "bar").put("name", p[1]);
            ArrayNode x = bar.putArray("x"), y = bar.putArray("y");
            for (JsonNode s : steps) {
                x.add(s.get("index"));
                y.add(s.path(p[0]).asDouble() / 1e6);
            }
            bar.put("hovertemplate", unit + " %{x}: %{y:.3f} ms<extra>" + p[1] + "</extra>");
        }
        ObjectNode other = data.addObject().put("type", "bar").put("name", "Other TornadoVM");
        ArrayNode ox = other.putArray("x"), oy = other.putArray("y");
        for (JsonNode s : steps) {
            ox.add(s.get("index"));
            double rest = s.path("time_ns").asDouble() - s.path("kernel_ns").asDouble() - s.path("copy_in_ns").asDouble()
                    - s.path("copy_out_ns").asDouble() - s.path("dispatch_ns").asDouble();
            oy.add(Math.max(0.0, rest) / 1e6);
        }
        other.put("hovertemplate", unit + " %{x}: %{y:.3f} ms<extra>Other</extra>");
        ObjectNode layout = fig.putObject("layout");
        ArrayNode shapes = layout.putArray("shapes"), annotations = layout.putArray("annotations");
        // phase sections: a dotted line where a phase starts, its name centred above it
        List<String> phases = new ArrayList<>();
        steps.forEach(s -> phases.add(s.path("phase").asText()));
        List<Integer> starts = new ArrayList<>();
        for (int i = 0; i < phases.size(); i++) if (i == 0 || !phases.get(i).equals(phases.get(i - 1))) starts.add(i);
        starts.add(phases.size());
        for (int k = 0; k + 1 < starts.size(); k++) {
            int a = starts.get(k), b = starts.get(k + 1);
            if (a > 0) {
                ObjectNode line = shapes.addObject().put("type", "line").put("x0", a - 0.5).put("x1", a - 0.5).put("xref", "x")
                        .put("y0", 0).put("y1", 1).put("yref", "y domain");
                line.putObject("line").put("dash", "dot").put("width", 1);
            }
            ObjectNode ann = annotations.addObject().put("x", (a + b - 1) / 2.0).put("y", 1.04).put("yref", "paper")
                    .put("text", phases.get(a)).put("showarrow", false);
            ann.putObject("font").put("size", 12);
        }
        List<Double> times = new ArrayList<>();
        steps.forEach(s -> times.add(s.path("time_ns").asDouble()));
        times.sort(Double::compare);
        double mid = times.get(times.size() / 2);
        boolean log = times.get(times.size() - 1) > 10 * (mid == 0 ? 1 : mid);  // e.g. the first token compiles
        layout.put("barmode", "stack");
        layout.putObject("title").put("text", "Device time per " + unit + " (ms)" + (log ? ", log scale" : ""));
        layout.putObject("xaxis").putObject("title").put("text", unit);
        ObjectNode yaxis = layout.putObject("yaxis");
        yaxis.putObject("title").put("text", "ms");
        yaxis.put("type", log ? "log" : "linear");
        layout.putObject("margin").put("t", 70);
        return uk.ac.manchester.tornado.perf.pulse.Charts.themed(fig, theme);
    }
}
