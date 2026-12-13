// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import uk.ac.manchester.tornado.perf.core.Command;
import uk.ac.manchester.tornado.perf.core.Json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The bridge API, without a window. */
class ApiTest {
    @TempDir
    Path tmp;

    Api api() throws Exception {
        Path settings = tmp.resolve("settings.json");
        Files.writeString(settings, "{\"sessions_dir\": " + Json.compact(tmp.resolve("sessions").toString()) + "}");
        return new Api(settings, null);
    }

    static JsonNode call(Api api, String name, Object... args) {
        JsonNode out = api.invoke(name, Json.MAPPER.valueToTree(List.of(args)));
        assertFalse(out.has("error"), name + ": " + out.path("error").asText());
        return out;
    }

    @Test
    void importAProfileAndSeeItInTornadoPulse() throws Exception {
        Api api = api();
        String sample = call(api, "examples").get("profile").asText();
        String id = call(api, "import_into_session", sample).get("session").asText();
        JsonNode list = call(api, "list_sessions");
        assertEquals(id, list.get("sessions").get(0).get("id").asText());
        JsonNode summary = call(api, "get_session", id).get("session").get("summaries").get("tornado-profiler");
        assertTrue(summary.get("metrics").get("kernel_time").asDouble() > 0);
        JsonNode view = call(api, "pulse_view", "", id, "ms", "", "dark");
        for (String fig : List.of("task_time_bar", "task_time_pie", "memory", "power", "copy", "breakdown_stacked",
                "breakdown_sunburst", "task_graph")) {
            assertTrue(view.get("figures").get(fig).get("data").isArray(), fig);
        }
        assertEquals(8, view.get("tables").get("summary").size());  // describe(): count ... max
        assertTrue(view.get("totals").get("task_graph_time").asDouble() > 500);  // ms
    }

    @Test
    void importABytecodeLogAndSeeItInTornadoViz() throws Exception {
        Api api = api();
        String sample = call(api, "examples").get("bytecodes").asText();
        String id = call(api, "import_into_session", sample).get("session").asText();
        JsonNode summary = call(api, "get_session", id).get("session").get("summaries").get("tornado-bytecodes");
        assertTrue(summary.get("metrics").get("task graphs").asInt() > 0, summary.toString());
        assertTrue(summary.get("tasks").size() > 0);
        JsonNode view = call(api, "viz_view", "", id, "dark");
        for (String fig : List.of("dependencies", "memory_timeline", "object_flow", "memory_usage", "object_persistence",
                "bytecode_distribution")) {
            assertTrue(view.get("figures").get(fig).get("data").isArray(), fig);
        }
        assertTrue(view.get("tasks").size() > 0 && view.get("bytecodes").size() > 0 && view.get("devices").size() > 0);
        JsonNode direct = call(api, "viz_view", sample, "", "dark");  // a file instead of a session: the same view
        assertEquals(view.get("metrics"), direct.get("metrics"));
        assertEquals(view.get("figures"), direct.get("figures"));

        Path notALog = tmp.resolve("notes.txt");
        Files.writeString(notALog, "hello\n");
        JsonNode bad = api.invoke("viz_view", Json.MAPPER.valueToTree(List.of(notALog.toString(), "", "light")));
        assertTrue(bad.path("error").asText().contains("No TornadoVM bytecode sections were found in notes.txt"), bad.toString());
    }

    @Test
    void deleteAndCleanUp() throws Exception {
        Api api = api();
        String sample = call(api, "examples").get("profile").asText();
        String a = call(api, "import_into_session", sample).get("session").asText();
        String b = call(api, "import_into_session", sample).get("session").asText();
        assertEquals(2, call(api, "cleanup_plan", List.of(a, b)).get("count").asInt());
        call(api, "delete_session", a);
        assertEquals(List.of(b), ids(call(api, "list_sessions")));
        JsonNode done = call(api, "delete_sessions", List.of(b));
        assertEquals(1, done.get("count").asInt());
        assertTrue(call(api, "list_sessions").get("sessions").isEmpty());
    }

    @Test
    void theMatMulExampleProject() throws Exception {
        Api api = api();
        JsonNode p = call(api, "create_example_project").get("project");
        assertEquals("file", p.get("config").get("mode").asText());
        assertTrue(p.get("config").get("java_file").asText().endsWith("MatMul.java"));
        assertTrue(Files.isRegularFile(Path.of(p.get("config").get("java_file").asText())));
        String id = p.get("id").asText();
        assertEquals(id, call(api, "list_projects").get("projects").get(0).get("id").asText());
        assertEquals("MatMul example", call(api, "get_project", id).get("project").get("name").asText());
        call(api, "delete_project", id);
        assertTrue(call(api, "list_projects").get("projects").isEmpty());
    }

    @Test
    void findingsBeforeAfterAndCopyAsCommand() throws Exception {
        Api api = api();
        String sample = call(api, "examples").get("profile").asText();
        String a = call(api, "import_into_session", sample).get("session").asText();
        String b = call(api, "import_into_session", sample).get("session").asText();
        JsonNode advice = call(api, "advise", a);
        assertEquals(a, advice.get("runs").get(0).get("session").asText());
        assertTrue(advice.get("runs").get(0).get("findings").size() > 0);
        JsonNode diff = call(api, "get_diff", b, a).get("diff");
        assertEquals(a, diff.get("before").asText());
        JsonNode cmp = call(api, "get_comparison", List.of(a, b), "dark");
        assertEquals(2, cmp.get("rows").size());
        assertTrue(cmp.get("figures").get("wall").get("data").isArray());
        JsonNode cmd = call(api, "profile_command", "code", Json.parse("{\"mode\": \"run\", \"goal\": \"quick\", \"targets\": [\"ptx:0:0\"], "
                + "\"cfg\": {\"mode\": \"file\", \"java_file\": \"/x/MatMul.java\", \"app_args\": [\"512\"]}}"));
        assertEquals("tornado-perf run --target ptx:0:0 --goal quick -- /x/MatMul.java 512", cmd.get("command").asText().replace("\"", ""));
    }

    @Test
    void saveAnHtmlReport() throws Exception {
        Api api = api();
        String sample = call(api, "examples").get("profile").asText();
        String id = call(api, "import_into_session", sample).get("session").asText();
        Path dest = tmp.resolve("report.html");
        assertEquals(dest.toString(), call(api, "save_report", id, dest.toString()).get("path").asText());
        String html = Files.readString(dest);
        for (String part : List.of("<h2>Overview</h2>", "<h2>Findings</h2>", "<h2>TornadoVM tasks</h2>", "TornadoVM time by component (ms)",
                "Plotly.newPlot(\"plot0\"", "<h2>Charts</h2>")) {
            assertTrue(html.contains(part), part);
        }
        assertEquals(1, html.split("<h2>Charts</h2>", -1).length - 1);
        assertTrue(api.invoke("open_artifact", Json.MAPPER.valueToTree(List.of(id, "../../settings.json", "jfr"))).get("error").asText()
                .contains("outside the session folder"));
        assertTrue(api.invoke("launch_tool_gui", Json.MAPPER.valueToTree(List.of("no-such-tool"))).get("error").asText().contains("Tool not installed"));
    }

    @Test
    void myApps() throws Exception {
        Api api = api();
        JsonNode jitllm = call(api, "list_apps").get("apps").get(0);
        assertEquals("jitllm", jitllm.get("id").asText());
        assertEquals(3, jitllm.get("depths").size());
        assertTrue(jitllm.get("choices").has("model"));
        assertEquals(0, jitllm.get("recordings").asInt());
        call(api, "save_app_values", "jitllm", java.util.Map.of("prompt", "hello", "max_new_tokens", 4));
        JsonNode values = call(api, "list_apps").get("apps").get(0).get("values");
        assertEquals("hello", values.get("prompt").asText());
        assertEquals("4", values.get("max_new_tokens").asText());
        assertTrue(api.invoke("record_app", Json.MAPPER.valueToTree(List.of("nope", "overview", java.util.Map.of()))).get("error").asText()
                .contains("Unknown app 'nope'"));
        String sample = call(api, "examples").get("profile").asText();
        String id = call(api, "import_into_session", sample).get("session").asText();
        JsonNode view = call(api, "app_view", id, "dark");
        assertTrue(view.get("session").get("has_profile").asBoolean());
        assertEquals(0, view.get("figures").size());

        JsonNode steps = Json.read(Path.of(System.getProperty("user.dir"))
                .resolve("../core/src/test/resources/parity/apps/expected.json")).get("jitllm-5").get("steps");
        JsonNode fig = Api.stepsFigure("token", steps.get("steps"), "light");
        assertEquals(5, fig.get("data").size());
        assertEquals("Device time per token (ms), log scale", fig.get("layout").get("title").get("text").asText());
        assertEquals(1, fig.get("layout").get("shapes").size());  // prefill | decode
        assertEquals(0.5, fig.get("layout").get("shapes").get(0).get("x0").asDouble());
        assertEquals("decode", fig.get("layout").get("annotations").get(1).get("text").asText());
    }

    @Test
    void everyBridgeMethodThePageCallsExists() throws Exception {
        // the page reaches Java only through call("name", ...): every name it passes, in either branch of a condition
        String js = Files.readString(Path.of(System.getProperty("user.dir")).resolve("src/main/resources/tornado-perf/web/app.js"));
        java.util.regex.Matcher call = java.util.regex.Pattern.compile("\\bcall\\(([^,)]*)").matcher(js);
        java.util.TreeSet<String> used = new java.util.TreeSet<>();
        while (call.find()) {
            java.util.regex.Matcher name = java.util.regex.Pattern.compile("[\"']([a-z][a-z0-9_]*)[\"']").matcher(call.group(1));
            while (name.find()) used.add(name.group(1));
        }
        assertTrue(used.size() > 40 && used.contains("set_baseline") && used.contains("clear_baseline"), used.toString());
        Api api = api();
        List<String> missing = new ArrayList<>();
        for (String m : used) if (!api.ported().contains(m)) missing.add(m);
        assertEquals(List.of(), missing);
        assertEquals("Unknown bridge method 'nope'.", api.invoke("nope", Json.array()).get("error").asText());
    }

    @Test
    void gpuServersMustBeInSettings() throws Exception {
        Api api = api();
        assertEquals("gpu-box is not one of the GPU servers in Settings.",
                api.invoke("start_remote", Json.MAPPER.valueToTree(List.of("gpu-box", List.of("run")))).get("error").asText());
        assertEquals("Unknown job", api.invoke("job_status", Json.MAPPER.valueToTree(List.of("job-9"))).get("error").asText());
        assertEquals("Invalid remote host.", api.invoke("remote_list", Json.MAPPER.valueToTree(List.of("-oProxyCommand=x"))).get("error").asText());
    }

    @Test
    void traceAProgramThroughTheBridge() throws Exception {
        String python = Command.which("python3").or(() -> Command.which("python")).map(Path::toString).orElse(null);
        assumeTrue(python != null, "the stand-in application needs Python");
        Path app = Path.of(System.getProperty("user.dir")).resolve("../testdata/fake_app.py").normalize();
        Api api = api();
        String command = Command.IS_WINDOWS ? "\"" + python + "\" \"" + app + "\" program 3"
                : uk.ac.manchester.tornado.perf.core.Shell.join(List.of(python, app.toString(), "program", "3"));
        java.util.Map<String, Object> cfg = java.util.Map.of("name", "bridge trace", "command", command, "sources", List.of("tornado-profiler"));
        String id = call(api, "start_trace", cfg).get("session").asText();
        JsonNode status = call(api, "run_status", id);
        for (int i = 0; i < 300 && status.get("running").asBoolean(); i++) {
            Thread.sleep(100);
            status = call(api, "run_status", id);
        }
        JsonNode session = status.get("session");
        assertEquals("completed", session.get("status").asText(), session.get("message").asText());
        assertEquals(3, session.get("summaries").get("tornado-profiler").get("executions").asInt());
        assertTrue(call(api, "pulse_view", "", id, "ms", "", "light").get("figures").has("task_time_bar"));

        JsonNode how = call(api, "prepare_collect", "from my IDE", List.of("tornado-profiler", "jfr")).get("instructions");
        assertTrue(how.get("jvm_options").asText().contains("-XX:StartFlightRecording"));
        if (Command.which("jcmd").isPresent()) assertTrue(call(api, "list_jvms").get("jvms").isArray());
    }

    @Test
    void systemPageHasToolCards() throws Exception {
        JsonNode sys = call(api(), "get_system");
        assertEquals(11, sys.get("tools").size());
        assertTrue(sys.get("environment").get("targets").size() >= 1);  // at least the plain-Java baseline
    }

    static List<String> ids(JsonNode list) {
        List<String> out = new ArrayList<>();
        list.get("sessions").forEach(s -> out.add(s.get("id").asText()));
        return out;
    }

    /** The real window: the system web view loads the UI and the page talks to Java (needs a display, e.g. Xvfb, and java/webview/build.sh). */
    @Test
    void windowSelfTest() throws Exception {
        boolean display = System.getenv("DISPLAY") != null || System.getProperty("os.name").toLowerCase().matches(".*(mac|win).*");
        assumeTrue(display, "no display (run under xvfb-run on Linux)");
        assumeTrue(Webview.candidates().stream().anyMatch(Files::isRegularFile), "no web view library (java/webview/build.sh)");
        Path settings = tmp.resolve("settings.json");
        Files.writeString(settings, "{\"sessions_dir\": " + Json.compact(tmp.resolve("sessions").toString()) + "}");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> cmd = new ArrayList<>(List.of(java, "--enable-native-access=ALL-UNNAMED"));
        if (NativeDesktop.MAC) cmd.add("-XstartOnFirstThread");  // the window runs on the first thread there
        cmd.addAll(List.of("-cp", System.getProperty("java.class.path"), "uk.ac.manchester.tornado.perf.app.Launcher",
                "--self-test", "--settings", settings.toString()));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        assertTrue(p.waitFor(120, TimeUnit.SECONDS), "the window did not close");
        String out = new String(p.getInputStream().readAllBytes());
        assertTrue(out.contains("\"ok\": true"), out);
    }

    @Test
    void settingsRefuseAJdkHomeThatIsNoJdk() throws Exception {
        Api api = api();
        Path jdk = Files.createDirectories(tmp.resolve("25.0.2-tem/bin")).getParent();
        Files.writeString(jdk.resolve("bin/java"), "");
        JsonNode r = api.invoke("save_settings", Json.MAPPER.valueToTree(List.of(java.util.Map.of("java_home", tmp.resolve("nowhere").toString()))));
        assertTrue(r.path("error").asText().contains("is not a JDK (it has no bin/java)"), r.toString());
        assertEquals("", call(api, "get_settings").path("settings").path("java_home").asText());
        call(api, "save_settings", java.util.Map.of("java_home", jdk.resolve("Contents/Home").toString()));
        assertEquals(jdk.toString(), call(api, "get_settings").path("settings").path("java_home").asText()); // saved as the JDK folder
        Files.delete(jdk.resolve("bin/java")); // the saved JDK goes away: other settings can still be saved
        call(api, "save_settings", java.util.Map.of("java_home", jdk.toString(), "remote_hosts", List.of("me@gpu")));
        assertEquals("me@gpu", call(api, "get_settings").at("/settings/remote_hosts/0").asText());
        r = api.invoke("save_settings", Json.MAPPER.valueToTree(List.of(java.util.Map.of("java_home", tmp.resolve("elsewhere").toString()))));
        assertTrue(r.path("error").asText().contains("is not a JDK"), r.toString()); // a new one is checked
    }
}
