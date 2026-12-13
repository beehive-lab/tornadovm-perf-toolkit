// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.cli;

import uk.ac.manchester.tornado.perf.core.PyJson;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import uk.ac.manchester.tornado.perf.core.Adapters;
import uk.ac.manchester.tornado.perf.core.Advisor;
import uk.ac.manchester.tornado.perf.core.Apps;
import uk.ac.manchester.tornado.perf.core.Attach;
import uk.ac.manchester.tornado.perf.core.Baselines;
import uk.ac.manchester.tornado.perf.core.Cleanup;
import uk.ac.manchester.tornado.perf.core.Comparison;
import uk.ac.manchester.tornado.perf.core.Environment;
import uk.ac.manchester.tornado.perf.core.Goals;
import uk.ac.manchester.tornado.perf.core.Json;
import uk.ac.manchester.tornado.perf.core.ToolOptions;
import uk.ac.manchester.tornado.perf.core.Probes;
import uk.ac.manchester.tornado.perf.core.Projects;
import uk.ac.manchester.tornado.perf.core.PyFormat;
import uk.ac.manchester.tornado.perf.core.Remote;
import uk.ac.manchester.tornado.perf.core.RunConfig;
import uk.ac.manchester.tornado.perf.core.Runner;
import uk.ac.manchester.tornado.perf.core.Session;
import uk.ac.manchester.tornado.perf.core.SessionStore;
import uk.ac.manchester.tornado.perf.core.Settings;
import uk.ac.manchester.tornado.perf.core.Shell;
import uk.ac.manchester.tornado.perf.core.Sweeps;
import uk.ac.manchester.tornado.perf.core.Target;
import uk.ac.manchester.tornado.perf.core.Trace;
import uk.ac.manchester.tornado.perf.core.HwCheck;
import uk.ac.manchester.tornado.perf.core.Validation;
import uk.ac.manchester.tornado.perf.core.WebViewSupport;
import uk.ac.manchester.tornado.perf.cli.ArgParse.Exit;
import uk.ac.manchester.tornado.perf.cli.ArgParse.UsageError;

import static uk.ac.manchester.tornado.perf.core.PyJson.pyJson;

/** The commands of {@code tornado-perf}: one method per command, called by {@link Cli#dispatch}. */
final class CliCommands {
    final Cli cli;

    CliCommands(Cli cli) {
        this.cli = cli;
    }

    int system() {
        Environment env = cli.discover();
        ArrayNode cards = env.availability();
        WebViewSupport.Status window = WebViewSupport.check();
        if (cli.json) {
            ObjectNode o = Json.object();
            o.set("environment", env.toJson());
            o.set("tools", cards);
            o.set("window", window.toJson());
            cli.emit(o, "");
            return 0;
        }
        Probes.Hardware hw = env.hardware;
        cli.print("OS        " + hw.os() + " " + hw.osRelease() + " (" + hw.arch() + ")");
        cli.print("CPU       " + hw.cpuModel() + " — " + (hw.coresPhysical() == null || hw.coresPhysical() == 0 ? "?" : hw.coresPhysical())
                + " cores / " + hw.coresLogical() + " threads");
        for (Probes.Gpu gpu : hw.gpus()) cli.print("GPU       " + gpu.name() + " [" + gpu.vendor() + "]");
        cli.print("TornadoVM " + (env.tornado.found ? (env.tornado.version.isEmpty() ? "?" : env.tornado.version) + " at " + env.tornado.sdk : "not found"));
        for (String e : env.tornado.errors) cli.print("          ! " + e);
        cli.print(env.jdk.found() ? "JDK       " + env.jdk.vendor() + " " + env.jdk.version() : "JDK       not found");
        if (window.ready()) {
            cli.print("Window    ready (" + window.engine() + ")");
        } else {
            cli.print("Window    not ready: " + window.problem());
            for (String step : window.install()) cli.print("          install: " + step);
            cli.print("          (the desktop window uses the system's web engine; the command line does not need it)");
        }
        cli.print("\nTargets");
        for (Target t : env.targets()) {
            cli.print("  " + Cli.ljust(t.key(), 12) + " " + t.label() + "  (" + t.vendor + " " + t.deviceType + (t.runtime.isEmpty() ? "" : ", " + t.runtime) + ")");
        }
        cli.print("\nTools");
        for (JsonNode card : cards) {
            String version = card.path("status").path("version").asText("");
            cli.print("  " + Cli.STATE_ICON.get(card.path("state").asText()) + " " + card.path("name").asText() + (version.isEmpty() ? "" : " " + version)
                    + ": " + card.path("summary").asText());
            String url = card.path("install").path("url").asText("");
            if (card.path("state").asText().equals("not_installed") && !url.isEmpty()) cli.print("      install: " + url);
        }
        return 0;
    }

    int project() throws IOException {
        switch (cli.str("action")) {
            case "create" -> {
                if (cli.str("path") == null) throw new IllegalArgumentException("Give the project folder or JAR: project create PATH");
                ObjectNode p = Projects.detect(Path.of(cli.str("path")), !cli.flag("no_build_tool"));
                if (cli.given("name")) p.put("name", cli.str("name"));
                p = cli.projects.save(p);
                JsonNode cfg = p.path("config");
                String main = !Json.text(cfg, "main_class").isEmpty() ? Json.text(cfg, "main_class") : !Json.text(cfg, "jar").isEmpty() ? Json.text(cfg, "jar") : "?";
                StringBuilder text = new StringBuilder("Created project " + Json.text(p, "id") + " (" + Json.text(p, "source") + ")\n  main class: " + main + "\n");
                for (String n : Json.strings(p.get("notes"))) text.append("  note: ").append(n).append('\n');
                ObjectNode o = Json.object();
                o.set("project", p);
                cli.emit(o, text.toString());
            }
            case "list" -> {
                List<ObjectNode> list = cli.projects.list();
                ObjectNode o = Json.object();
                ArrayNode arr = o.putArray("projects");
                List<String> lines = new ArrayList<>();
                for (ObjectNode p : list) {
                    arr.add(p);
                    lines.add(Cli.ljust(Json.text(p, "id"), 36) + " " + Cli.ljust(Json.text(p, "source"), 8) + " " + Json.text(p, "name"));
                }
                cli.emit(o, lines.isEmpty() ? "No projects." : String.join("\n", lines));
            }
            default -> {
                ObjectNode p = cli.projects.get(cli.str("path") == null ? "" : cli.str("path"));
                List<Session> history = cli.projects.history(Json.text(p, "id"), cli.sessions);
                ObjectNode o = Json.object();
                o.set("project", p);
                ArrayNode ids = o.putArray("sessions");
                StringBuilder text = new StringBuilder(pyJson(p, 2)).append('\n');
                List<String> lines = new ArrayList<>();
                for (Session s : history) {
                    ids.add(s.id());
                    lines.add("  " + s.id() + " " + s.status());
                }
                cli.emit(o, text + String.join("\n", lines));
            }
        }
        return 0;
    }

    int runCmd() throws IOException {
        Environment env = cli.discover();
        Target t = Cli.target(env, cli.str("target"));
        Session session = new Runner(cli.sessions).start(env, cli.appConfig("cli"), t, cli.tools("code", env, List.of(t), "run"), true);
        cli.learn(List.of(session.id()));
        ObjectNode data = cli.sessionResult(session);
        if (cli.json) {
            cli.emit(data, "");
        } else {
            Double w = session.wallTime();
            String wall = w != null && w != 0 ? PyFormat.fixed(w, 3) + " s (median of " + session.wallTimes().size() + ")" : "-";
            cli.print(session.status() + ": session " + session.id() + "\n  wall time " + wall);
            if (!session.message().isEmpty()) cli.print("  " + session.message());
            if (data.has("diff")) cli.print("  vs previous run: " + data.get("diff").path("summary").asText());
            cli.printFindings(data.get("advice"));
        }
        return session.status().equals(Session.COMPLETED) ? 0 : 1;
    }

    List<Target> targets(Environment env) {
        List<Target> out = new ArrayList<>();
        for (String k : cli.strs("target")) out.add(Cli.target(env, k));
        return out;
    }

    int compareCmd() throws IOException {
        Environment env = cli.discover();
        List<Target> targets = targets(env);
        Session parent = new Runner(cli.sessions).startComparison(env, cli.appConfig("cli"), targets, cli.tools("code", env, targets, "compare"), true);
        cli.learn(parent.children());
        ObjectNode data = cli.sessionResult(parent);
        if (cli.json) {
            cli.emit(data, "");
            return 0;
        }
        for (JsonNode row : data.get("comparison").path("rows")) {
            double sp = row.path("speedup").asDouble(0), wt = row.path("wall_time_s").asDouble(0);
            String speed = sp != 0 ? PyFormat.fixed(sp, 2) + "x" : "-";
            String wall = wt != 0 ? PyFormat.fixed(wt, 3) + " s" : "-";
            cli.print(Cli.ljust(row.path("label").asText(), 50) + " " + Cli.rjust(wall, 12) + " " + Cli.rjust(speed, 8) + "  " + row.path("status").asText());
        }
        for (JsonNode hint : Comparison.dropCovered(data.get("comparison").path("hints"), data.get("advice"))) {
            String t = hint.path("target").asText("");
            cli.print("[" + hint.path("level").asText() + "] " + (t.isEmpty() ? "" : t + ": ") + hint.path("text").asText());
        }
        cli.printFindings(data.get("advice"));
        return 0;
    }

    int sweep() throws IOException {
        Environment env = cli.discover();
        Sweeps.Spec spec = new Sweeps.Spec(cli.str("param"), Sweeps.parseValues(cli.str("values")), cli.str("where"), cli.str("template") == null ? "" : cli.str("template"));
        List<Target> targets = targets(env);
        Session parent = Sweeps.start(new Runner(cli.sessions), env, cli.appConfig("cli"), targets, cli.tools("code", env, targets, "sweep"), spec, true);
        cli.learn(parent.children());
        ObjectNode data = cli.sessionResult(parent);
        if (cli.json) {
            cli.emit(data, "");
            return 0;
        }
        JsonNode result = data.get("sweep");
        List<String> head = new ArrayList<>();
        for (JsonNode t : result.path("targets")) {
            String l = t.path("label").asText();
            head.add(Cli.rjust(l.substring(0, Math.min(22, l.length())), 24));
        }
        cli.print(Cli.rjust(spec.parameter(), 10) + " " + String.join(" ", head));
        for (JsonNode row : result.path("rows")) {
            List<String> cells = new ArrayList<>();
            for (JsonNode t : result.path("targets")) {
                double v = row.path("times").path(t.path("key").asText()).asDouble(0);
                cells.add(Cli.rjust(v != 0 ? PyFormat.fixed(v, 3) + " s" : "-", 24));
            }
            cli.print(Cli.rjust(row.path("value").asText(), 10) + " " + String.join(" ", cells));
        }
        for (JsonNode line : result.path("summary")) cli.print(line.asText());
        return 0;
    }

    List<String> sources() {
        if (cli.given("source")) return cli.strs("source");
        if (cli.given("goal")) return Goals.tools(cli.str("goal"), "app", null, null, null);
        return List.of("tornado-profiler", "jfr");
    }

    int trace() throws IOException {
        List<String> rest = new ArrayList<>(cli.strs("command_args"));
        if (!rest.isEmpty() && rest.get(0).equals("--")) rest.remove(0);
        String command = cli.given("command") ? cli.str("command") : rest.isEmpty() ? "" : Shell.join(rest);
        String ready = "none", value = "";
        for (String kind : List.of("url", "port", "log")) {
            if (cli.given("ready_" + kind)) {
                ready = kind;
                value = cli.str("ready_" + kind);
            }
        }
        ObjectNode cfg = Json.object();
        cfg.put("name", cli.given("name") ? cli.str("name") : "trace").put("command", command).put("shell", cli.flag("shell"))
                .put("working_dir", cli.given("cwd") ? cli.str("cwd") : "");
        cfg.set("sources", Json.toArray(sources()));
        cfg.put("ready", ready).put("ready_value", value).put("workload", cli.given("workload") ? cli.str("workload") : "")
                .put("stop", cli.str("stop")).put("stop_after_s", (Double) cli.a.get("duration")).put("project", cli.given("group") ? cli.str("group") : "");
        Session session = Trace.start(new Runner(cli.sessions), cli.discover(), Trace.Config.fromJson(cfg), true);
        return cli.sessionOutcome(session, cli.sessionResult(session), session.status() + ": session " + session.id() + " · device: " + Cli.label(session));
    }

    int app() throws IOException {
        Map<String, Apps.Recipe> recipes = Apps.loadRecipes(cli.sessions.root());
        if (cli.str("action").equals("list")) {
            ObjectNode o = Json.object();
            ArrayNode rows = o.putArray("apps");
            List<String> lines = new ArrayList<>();
            for (Apps.Recipe r : recipes.values()) {
                Map<String, String> values = Apps.resolve(r, null);
                ObjectNode x = r.toJson(values);
                List<String> problems = Apps.check(r, values);
                x.set("problems", Json.toArray(problems));
                ObjectNode choices = x.putObject("choices");
                for (JsonNode st : r.settings()) {
                    if (st.path("kind").asText().equals("file")) choices.set(st.path("id").asText(), Json.toArray(Apps.choices(st)));
                }
                rows.add(x);
                List<String> depths = new ArrayList<>();
                for (JsonNode d : x.path("depths")) depths.add(d.path("id").asText());
                lines.add(Cli.ljust(Json.text(x, "id"), 10) + " " + Cli.ljust(Json.text(x, "name"), 10) + " depths: " + String.join(", ", depths)
                        + (problems.isEmpty() ? "" : "\n           ! " + String.join(" ", problems)));
            }
            cli.emit(o, String.join("\n", lines));
            return 0;
        }
        String id = cli.str("app");
        if (id == null || id.isEmpty() || !recipes.containsKey(id)) throw new IllegalArgumentException("Choose an app: " + String.join(", ", recipes.keySet()));
        ObjectNode values = Json.object();
        for (String item : cli.strs("set") == null ? List.<String>of() : cli.strs("set")) {
            int eq = item.indexOf('=');
            if (eq < 0) throw new IllegalArgumentException("--set expects KEY=VALUE, not " + PyFormat.repr(item));
            values.put(item.substring(0, eq), item.substring(eq + 1));
        }
        Environment env = cli.discover();
        ObjectNode cfg = Apps.traceConfig(recipes.get(id), cli.str("depth"), values, env, cli.given("name") ? cli.str("name") : "", System.getenv());
        Session session = Trace.start(new Runner(cli.sessions), env, Trace.Config.fromJson(cfg), true);
        ObjectNode data = cli.sessionResult(session);
        JsonNode app = session.summaries() != null ? session.summaries().path("app") : Json.object();
        List<String> lines = new ArrayList<>(List.of(session.status() + ": session " + session.id() + " · " + Cli.label(session)));
        if (!session.message().isEmpty()) lines.add("  " + session.message());
        for (JsonNode row : app.path("metrics").path("rows")) {
            lines.add("  " + Cli.ljust(row.path("metric").asText(), 28) + " " + Cli.rjust(PyFormat.fixed(row.path("value").asDouble(0), 2), 10) + " "
                    + Cli.ljust(row.path("unit").asText(), 6) + " " + row.path("detail").asText());
        }
        for (JsonNode ph : app.path("steps").path("phases")) {
            lines.add("  " + Cli.ljust(ph.path("phase").asText(), 10) + " " + Cli.rjust(ph.path("steps").asText(), 5) + " steps · first "
                    + PyFormat.fixed(ph.path("first_ns").asDouble() / 1e6, 1) + " ms · median " + PyFormat.fixed(ph.path("median_ns").asDouble() / 1e6, 2)
                    + " ms · p90 " + PyFormat.fixed(ph.path("p90_ns").asDouble() / 1e6, 2) + " ms (device time)");
        }
        cli.emit(data, String.join("\n", lines));
        if (!cli.json) cli.printFindings(data.get("advice"));
        return session.status().equals(Session.COMPLETED) ? 0 : 1;
    }

    int collect() throws IOException {
        Runner runner = new Runner(cli.sessions);
        Environment env = cli.discover();
        if (cli.str("action").equals("prepare")) {
            Object[] r = Trace.prepareCollect(runner, env, cli.given("target") ? cli.str("target") : "collect", sources());
            Session session = (Session) r[0];
            JsonNode how = (JsonNode) r[1];
            String text = "Session " + session.id() + " is waiting. Start your application with these JVM settings:\n\n  "
                    + how.path("posix_shell").asText() + "\n\n(PowerShell: " + how.path("powershell").asText() + ")\n(IDE VM options: "
                    + how.path("jvm_options").asText() + ")\n";
            if (how.path("needs_output").asBoolean()) text += "\nSend the application's output to: " + how.path("output_file").asText() + "\n";
            text += "\nWhen the application has stopped: tornado-perf collect finish " + session.id();
            ObjectNode o = Json.object();
            o.set("session", session.json());
            o.set("instructions", how);
            cli.emit(o, text);
            return 0;
        }
        Session session = Trace.finishCollect(runner, env, cli.str("target") == null ? "" : cli.str("target"));
        return cli.sessionOutcome(session, cli.sessionResult(session), session.status() + ": session " + session.id());
    }

    int jvms() {
        if (cli.a.get("command_of") != null) {
            ObjectNode info = Attach.jvmCommand(cli.discover(), (Integer) cli.a.get("command_of"));
            StringBuilder text = new StringBuilder(info.path("command").asText());
            for (JsonNode n : info.path("notes")) text.append("\n# ").append(n.asText());
            String wd = info.path("working_dir").asText("");
            if (!wd.isEmpty()) text.append("\n# working directory: ").append(wd);
            ObjectNode o = Json.object();
            o.set("command", info);
            cli.emit(o, text.toString());
            return 0;
        }
        List<Attach.Jvm> procs = Attach.listJvms(cli.discover());
        ObjectNode o = Json.object();
        ArrayNode arr = o.putArray("jvms");
        List<String> lines = new ArrayList<>();
        for (Attach.Jvm p : procs) {
            arr.add(p.toJson());
            lines.add(Cli.rjust(p.pid(), 8) + "  " + (p.tornado() ? "[TornadoVM] " : "") + p.main());
        }
        cli.emit(o, lines.isEmpty() ? "No JVMs found." : String.join("\n", lines));
        return 0;
    }

    int attach() throws IOException {
        Environment env = cli.discover();
        long pid = (Integer) cli.a.get("pid");
        String main = Attach.listJvms(env).stream().filter(p -> p.pid() == pid).map(Attach.Jvm::main).findFirst().orElse("");
        if (main.isEmpty()) throw new IllegalArgumentException("No JVM with pid " + pid + " (see `tornado-perf jvms`).");
        Session session = Attach.start(new Runner(cli.sessions), env, pid, main, cli.tools("jvm", env, List.of(), "run"), (Double) cli.a.get("duration"), "", true);
        return cli.sessionOutcome(session, cli.sessionResult(session), session.status() + ": session " + session.id());
    }

    int report() throws IOException {
        Path out = Path.of(cli.str("html"));
        Files.writeString(out, Report.renderSession(cli.sessions, cli.str("session"), null));
        ObjectNode o = Json.object();
        o.put("report", out.toString());
        cli.emit(o, "Report written to " + out);
        return 0;
    }

    int gate() throws IOException {
        Session baseline = null;
        String b = cli.str("baseline");
        if (b != null && !b.isEmpty()) {
            if (b.endsWith(".zip")) {
                if (Files.isRegularFile(Path.of(b))) baseline = cli.sessions.importZip(Path.of(b), true);  // missing: first run
            } else {
                baseline = cli.sessions.get(b);
            }
        }
        Environment env = cli.discover();
        RunConfig cfg = cli.appConfig("gate");
        Object repeat = cli.a.get("repeat");
        if (cfg.repetitions < 3 && (repeat == null || (Integer) repeat == 0)) cfg.repetitions = 3;  // a gate needs a median and the noise
        Target t = Cli.target(env, cli.str("target"));
        Session session = new Runner(cli.sessions).start(env, cfg, t, cli.tools("code", env, List.of(t), "run"), true);
        if (baseline == null) baseline = Baselines.baselineFor(cli.sessions, session);
        double threshold = (Double) cli.a.get("threshold");
        ObjectNode result = Json.object();
        result.set("session", session.json());
        if (baseline != null) result.put("baseline", baseline.id()); else result.putNull("baseline");
        result.put("regression", false);
        int code = session.status().equals(Session.COMPLETED) ? 0 : 1;
        if (baseline != null && code == 0) {
            ObjectNode d = Comparison.diff(baseline, session);
            result.set("diff", d);
            JsonNode wall = null;
            for (JsonNode r : d.path("rows")) if (r.path("metric").asText().startsWith("Wall")) { wall = r; break; }
            Double bcv = baseline.wallTimeCv(), scv = session.wallTimeCv();
            double noise = Math.max(bcv == null ? 0 : bcv, scv == null ? 0 : scv);
            if (wall != null && wall.path("change").isNumber() && wall.get("change").asDouble() > Math.max(threshold, 2 * noise)) {
                result.put("regression", true);
                code = 2;
            }
        }
        if (cli.given("report")) {
            Files.writeString(Path.of(cli.str("report")), Report.renderSession(cli.sessions, session.id(), baseline));
            result.put("report", cli.str("report"));
        }
        if (cli.given("save_baseline") && session.status().equals(Session.COMPLETED)) {
            cli.sessions.exportZip(session.id(), Path.of(cli.str("save_baseline")), env.jdk.jfr(), new ArrayList<>());
            result.put("saved_baseline", cli.str("save_baseline"));
        }
        List<String> text = new ArrayList<>(List.of(session.status() + ": session " + session.id()));
        if (result.has("diff")) text.add(result.get("diff").path("summary").asText());
        if (result.get("regression").asBoolean()) {
            text.add("REGRESSION: wall time grew by more than " + PyFormat.pct0(threshold) + " (and more than the noise).");
        } else if (baseline == null) {
            text.add("No baseline given: nothing to compare (use --save-baseline to create one).");
        }
        cli.emit(result, String.join("\n", text));
        return code;
    }

    int remote() throws IOException {
        String command = cli.settings.remoteCommand == null || cli.settings.remoteCommand.isEmpty() ? "tornado-perf" : cli.settings.remoteCommand;
        String host = cli.str("host"), action = cli.str("action");
        List<String> rest = cli.strs("rest");
        if (action.equals("list")) {
            JsonNode list = Remote.listRemote(host, command);
            ObjectNode o = Json.object();
            o.put("host", host);
            o.set("sessions", list);
            List<String> lines = new ArrayList<>();
            for (JsonNode s : list) {
                lines.add(Cli.ljust(s.path("id").asText(), 48) + " " + Cli.ljust(s.path("kind").asText(), 10) + " " + Cli.ljust(s.path("status").asText(), 10)
                        + " " + s.path("name").asText());
            }
            cli.emit(o, String.join("\n", lines));
            return 0;
        }
        if (action.equals("fetch")) {
            if (rest.isEmpty()) throw new IllegalArgumentException("Give the remote session id: remote HOST fetch SESSION");
            Session session = Remote.fetchById(host, rest.get(0), cli.sessions, command);
            ObjectNode o = Json.object();
            o.set("session", session.json());
            o.put("folder", cli.sessions.path(session.id()).toString());
            cli.emit(o, "Fetched " + session.id() + " from " + host);
            return 0;
        }
        List<String> args = new ArrayList<>(List.of(action));
        args.addAll(rest);
        Object[] r = Remote.remoteSession(host, args, cli.sessions, command);
        Session session = (Session) r[0];
        JsonNode remote = (JsonNode) r[1];
        ObjectNode data = cli.sessionResult(session);
        ObjectNode rem = data.putObject("remote");
        rem.put("host", host);
        JsonNode rid = remote.path("session").path("id");
        if (rid.isMissingNode() || rid.isNull()) rem.putNull("session"); else rem.set("session", rid);
        return cli.sessionOutcome(session, data, session.status() + ": session " + session.id() + " (captured on " + host + ", copied to "
                + data.get("folder").asText() + ")");
    }

    int baseline() throws IOException {
        String id = cli.str("session");
        Session session = cli.sessions.get(id);
        ObjectNode o = Json.object();
        switch (cli.str("action")) {
            case "set" -> {
                Baselines.set(cli.sessions, id);
                o.put("baseline", id);
                cli.emit(o, id + " is now the baseline for " + (session.project().isEmpty() ? session.name() : session.project()) + " on " + Cli.label(session));
            }
            case "clear" -> {
                Baselines.clear(cli.sessions, id);
                o.putNull("baseline");
                cli.emit(o, "Baseline cleared.");
            }
            default -> {
                Session base = Baselines.baselineFor(cli.sessions, session);
                String current = Baselines.isBaseline(cli.sessions, session) ? id : base != null ? base.id() : null;
                if (current == null) o.putNull("baseline"); else o.put("baseline", current);
                cli.emit(o, current != null ? current : "No baseline for this project and device.");
            }
        }
        return 0;
    }

    int goals() {
        ObjectNode o = Json.object();
        ArrayNode arr = o.putArray("goals");
        List<String> lines = new ArrayList<>();
        for (Goals.Goal g : Goals.GOALS) {
            arr.add(g.toJson());
            lines.add(Cli.ljust(g.id(), 10) + " " + Cli.ljust(g.name(), 26) + " [" + String.join(", ", g.targets()) + "]  " + g.question());
        }
        cli.emit(o, String.join("\n", lines));
        return 0;
    }

    int rerun() throws IOException {
        Runner runner = new Runner(cli.sessions);
        Session started = runner.rerun(cli.discover(), cli.str("session"), null, cli.flag("trust"));
        Session session = runner.waitFor(started.id());
        List<String> ids = new ArrayList<>(List.of(session.id()));
        ids.addAll(session.children());
        cli.learn(ids);
        ObjectNode data = cli.sessionResult(session);
        cli.emit(data, session.status() + ": session " + session.id()
                + (data.has("diff") ? "\n  vs previous run: " + data.get("diff").path("summary").asText() : ""));
        return session.status().equals(Session.COMPLETED) ? 0 : 1;
    }

    int advise() throws IOException {
        ObjectNode advice = Advisor.adviseSession(cli.sessions, cli.str("session"), null);
        if (cli.json) {
            ObjectNode o = Json.object();
            o.set("advice", advice);
            cli.emit(o, "");
        } else {
            cli.printFindings(advice);
        }
        return 0;
    }

    /** f"{v:,.4g}" */
    static String g4(JsonNode v) {
        if (v == null || v.isNull() || v.isMissingNode()) return "-";
        String s = PyFormat.g(v.asDouble(), 4);
        if (s.contains("e") || s.contains("n") || s.contains("i")) return s;
        boolean neg = s.startsWith("-");
        String body = neg ? s.substring(1) : s;
        int dot = body.indexOf('.');
        String ip = dot < 0 ? body : body.substring(0, dot), fp = dot < 0 ? "" : body.substring(dot);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ip.length(); i++) {
            if (i > 0 && (ip.length() - i) % 3 == 0) sb.append(',');
            sb.append(ip.charAt(i));
        }
        return (neg ? "-" : "") + sb + fp;
    }

    /** f"{v:+.1%}" */
    static String signedPct1(double v) {
        String p = PyFormat.pct1(v);
        return p.startsWith("-") ? p : "+" + p;
    }

    int diffCmd() throws IOException {
        Session before = cli.sessions.get(cli.str("before"));
        Session after = cli.str("after").equals("latest") ? null : cli.sessions.get(cli.str("after"));
        if (after == null) {
            String key = before.target() == null ? "" : Json.text(before.target(), "key");
            after = cli.sessions.list().stream().filter(s -> s.project().equals(before.project()) && s.kind().equals("run")
                    && (s.target() == null ? "" : Json.text(s.target(), "key")).equals(key) && !s.id().equals(before.id())).findFirst()
                    .orElseThrow(() -> new Exit("No later run of the same project and device.", "nothing-to-compare"));
        }
        ObjectNode result = Comparison.diff(before, after);
        List<String> lines = new ArrayList<>();
        for (JsonNode r : result.path("rows")) {
            String change = r.path("change").isNumber() ? signedPct1(r.get("change").asDouble()) : "";
            lines.add(Cli.ljust(r.path("metric").asText(), 28) + " " + Cli.rjust(g4(r.get("before")), 12) + " → " + Cli.ljust(g4(r.get("after")), 12) + " "
                    + Cli.ljust(r.path("unit").asText(), 3) + " " + change);
        }
        ObjectNode o = Json.object();
        o.set("diff", result);
        lines.add(result.path("summary").asText());
        cli.emit(o, String.join("\n", lines));
        Double failAbove = (Double) cli.a.get("fail_above");
        if (failAbove != null) {
            for (JsonNode r : result.path("rows")) {
                if (!r.path("metric").asText().startsWith("Wall")) continue;
                if (r.path("change").isNumber() && r.get("change").asDouble() > failAbove) {
                    cli.err.println("Regression: wall time +" + PyFormat.pct1(r.get("change").asDouble()) + " > " + PyFormat.pct1(failAbove));
                    return 2;
                }
                break;
            }
        }
        return 0;
    }

    int importCmd() throws IOException {
        Session session = cli.sessions.importFile(Path.of(cli.str("file")), cli.str("tool"), null);
        ObjectNode o = Json.object();
        o.set("session", session.json());
        o.set("advice", Advisor.adviseSession(cli.sessions, session.id(), null));
        cli.emit(o, "Imported into session " + session.id());
        return 0;
    }

    int sessionsCmd() throws IOException {
        List<String> ids = cli.strs("ids");
        if ("delete".equals(cli.str("action"))) return sessionsDelete(ids);
        if (!ids.isEmpty()) throw new IllegalArgumentException("Session ids go with 'sessions delete'.");
        String project = cli.str("project");
        ObjectNode o = Json.object();
        o.put("folder", cli.sessions.root().toString());
        ArrayNode arr = o.putArray("sessions");
        List<String> lines = new ArrayList<>();
        for (Session s : cli.sessions.list()) {
            if (project != null && !project.isEmpty() && !s.project().equals(project)) continue;
            ObjectNode r = arr.addObject();
            r.put("id", s.id()).put("name", s.name()).put("kind", s.kind()).put("status", s.status()).put("project", s.project())
                    .put("target", s.target() == null ? "" : Json.text(s.target(), "label"));
            Double w = s.wallTime();
            if (w == null) r.putNull("wall_time_s"); else r.put("wall_time_s", w);
            lines.add(Cli.ljust(s.id(), 48) + " " + Cli.ljust(s.kind(), 10) + " " + Cli.ljust(s.status(), 10) + " " + s.name());
        }
        cli.emit(o, String.join("\n", lines));
        return 0;
    }

    int sessionsDelete(List<String> ids) throws IOException {
        Double older = (Double) cli.a.get("older_than");
        if (ids.isEmpty() && !cli.flag("failed") && older == null) {
            throw new IllegalArgumentException("Say what to delete: session ids, --failed and/or --older-than (e.g. 30d).");
        }
        Cleanup.Plan todo = Cleanup.plan(cli.sessions, ids, cli.flag("failed"), older, List.of());
        List<String> lines = new ArrayList<>();
        for (ObjectNode d : todo.delete()) {
            lines.add(Cli.ljust(Json.text(d, "id"), 48) + " " + Cli.ljust(Json.text(d, "status"), 10) + " " + Cli.rjust(Cleanup.humanBytes(d.path("bytes").asDouble()), 9)
                    + "  " + Json.text(d, "reason"));
        }
        for (ObjectNode k : todo.keep()) lines.add("keep " + Cli.ljust(Json.text(k, "id"), 43) + " " + Json.text(k, "reason"));
        String summary = todo.delete().size() + " session(s), " + Cleanup.humanBytes(todo.bytes());
        if (cli.flag("dry_run") || todo.delete().isEmpty()) {
            ObjectNode o = Json.object();
            o.put("dry_run", true);
            o.setAll(plan(todo));
            lines.add(todo.delete().isEmpty() ? "Nothing to delete." : "Would delete " + summary + ".");
            cli.emit(o, String.join("\n", lines));
            return 0;
        }
        if (!cli.flag("yes")) {
            BufferedReader in = Cli.console;
            if (cli.json || in == null) throw new IllegalArgumentException("Add --yes to delete without asking (or --dry-run to see what would go).");
            cli.print(String.join("\n", lines));
            cli.out.print("Delete " + summary + "? [y/N] ");
            cli.out.flush();
            String answer = in.readLine();
            answer = answer == null ? "" : answer.strip().toLowerCase(Locale.ROOT);
            if (!answer.equals("y") && !answer.equals("yes")) {
                cli.print("Nothing deleted.");
                return 1;
            }
        }
        ObjectNode done = Cleanup.apply(cli.sessions, todo);
        ObjectNode o = plan(todo);
        o.setAll(done);
        o.remove("size");
        cli.emit(o, "Deleted " + summary + ".");
        return 0;
    }

    /** The cleanup plan as the command line prints it (the app adds a readable size; the command line does not). */
    static ObjectNode plan(Cleanup.Plan todo) {
        ObjectNode o = todo.toJson();
        o.remove("size");
        return o;
    }

    int validate() throws IOException {
        Environment env = cli.discover();
        RunConfig config = cli.given("app") || cli.given("project") ? cli.appConfig("validation") : Validation.defaultApp();
        Consumer<String> progress = cli.json ? s -> { } : cli::print;
        ObjectNode report = Validation.validate(env, cli.sessions, config, cli.strs("tool"), cli.flag("include_unsupported"), progress);
        Path[] files = Validation.writeReport(report, Path.of(cli.str("out")));
        ObjectNode o = Json.object();
        o.set("report", report);
        o.set("files", Json.toArray(List.of(files[1].toString(), files[0].toString())));
        cli.emit(o, "Report written to " + files[1] + " and " + files[0]);
        return 0;
    }

    /** Exit code 1 when a check failed. */
    int hwcheck() throws IOException {
        Environment env = cli.discover();
        RunConfig config = cli.given("app") || cli.given("project") ? cli.appConfig("hwcheck") : Validation.defaultApp();
        Consumer<String> progress = cli.json ? s -> { } : cli::print;
        ObjectNode report = HwCheck.run(env, cli.sessions,
                new HwCheck.Options(cli.strs("check"), cli.strs("expect"), config, cli.flag("include_unsupported")), progress);
        Path[] files = HwCheck.writeReport(report, Path.of(cli.str("out")));
        ObjectNode o = Json.object();
        o.set("report", report);
        o.set("files", Json.toArray(List.of(files[1].toString(), files[0].toString())));
        JsonNode counts = report.get("counts");
        cli.emit(o, (report.get("passed").asBoolean() ? "Passed" : "Failed") + ": " + counts.get("pass") + " passed, " + counts.get("fail")
                + " failed, " + counts.get("skip") + " skipped, " + counts.get("manual") + " manual. Report written to " + files[1]
                + " and " + files[0]);
        return report.get("passed").asBoolean() ? 0 : 1;
    }
}
