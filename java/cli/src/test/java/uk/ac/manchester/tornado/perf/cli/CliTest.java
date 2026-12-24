// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.cli;

import uk.ac.manchester.tornado.perf.core.PyJson;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import uk.ac.manchester.tornado.perf.core.Command;
import uk.ac.manchester.tornado.perf.core.Golden;
import uk.ac.manchester.tornado.perf.core.Json;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The tornado-perf command line: help, usage errors, --json documents and exit codes, against the expected results. */
class CliTest {
    static final Path ROOT = Path.of(System.getProperty("user.dir")).resolve("../..").normalize();
    static final Path FIXTURES = Path.of(System.getProperty("user.dir")).resolve("src/test/resources/parity/cli");
    static final Path DATA = ROOT.resolve("java/testdata");

    @TempDir
    Path tmp;

    record Out(int code, String stdout, String stderr) {
        JsonNode json() { return Json.parse(stdout); }
    }

    @BeforeEach
    void columns() {
        ArgParse.Parser.columns = 80;
    }

    @AfterEach
    void reset() {
        ArgParse.Parser.columns = 0;
    }

    Out cli(Path settings, Path sdk, String... args) {
        List<String> argv = new ArrayList<>(List.of("--settings", settings.toString(), "--tornado-sdk", sdk.toString()));
        argv.addAll(List.of(args));
        ByteArrayOutputStream o = new ByteArrayOutputStream(), e = new ByteArrayOutputStream();
        int code = Cli.run(argv.toArray(String[]::new), new PrintStream(o, true, StandardCharsets.UTF_8), new PrintStream(e, true, StandardCharsets.UTF_8));
        return new Out(code, o.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"), e.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"));
    }

    Path settings(Path sessions) throws Exception {
        Path s = tmp.resolve("settings.json");
        Files.writeString(s, "{\"sessions_dir\": " + Json.compact(sessions.toString()) + "}");
        return s;
    }

    @Test
    void helpUsageErrorsAndGoalsAsExpected() throws Exception {
        Path settings = settings(tmp.resolve("sessions"));
        int n = 0;
        try (Golden g = new Golden(FIXTURES.resolve("expected.json"))) {
            for (JsonNode c : g.want("/cases")) {
                List<String> args = Json.strings(c.get("args"));
                Out out = args.equals(List.of("--settings")) ? cliRaw("--settings") : cli(settings, tmp.resolve("no-sdk"), args.toArray(String[]::new));
                String where = String.join(" ", args);
                String t = tmp.toString();
                String at = "/cases/" + n;
                g.check(at + "/stdout", portable(out.stdout, t), (w, x) -> assertEquals(w.asText(), x.asText(), where + " (stdout)"));
                g.check(at + "/stderr", portable(out.stderr, t), (w, x) -> assertEquals(w.asText(), x.asText(), where + " (stderr)"));
                g.check(at + "/code", Json.MAPPER.getNodeFactory().numberNode(out.code), (w, x) -> assertEquals(w.asInt(), x.asInt(), where + " (exit code)"));
                n++;
            }
        }
        assertTrue(n > 60);
    }

    /** Output with the temporary folder as {TMP} and forward slashes, the same on every OS. */
    static String portable(String text, String tmp) {
        return text.replace(tmp.replace("\\", "\\\\"), "{TMP}").replace(tmp, "{TMP}").replace("\\\\", "/").replace('\\', '/');
    }



    Out cliRaw(String... args) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(), e = new ByteArrayOutputStream();
        int code = Cli.run(args, new PrintStream(o, true, StandardCharsets.UTF_8), new PrintStream(e, true, StandardCharsets.UTF_8));
        return new Out(code, o.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"), e.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"));
    }

    @Test
    void aBugIsAnErrorDocumentToo() {
        assertEquals("internal", Cli.described(new NullPointerException("x"))[1]);
        assertEquals("error", Cli.described(new IllegalArgumentException("x"))[1]);
        assertEquals("error", Cli.described(new java.io.IOException("x"))[1]);
    }

    @Test
    void jsonAsPythonWritesIt() throws Exception {
        JsonNode expected = Json.read(FIXTURES.resolve("expected.json"));
        assertEquals(expected.get("sample_dumps").asText(), PyJson.pyJson(expected.get("sample"), 2));
        assertEquals(expected.get("sample_compact").asText(), PyJson.pyJson(expected.get("sample"), -1));
    }

    @Test
    void theDesktopAppOrTheCommandLine() {
        assertFalse(Cli.isCommandLine(new String[0]));
        assertFalse(Cli.isCommandLine(new String[]{"--screenshot", "x.png"}));
        assertTrue(Cli.isCommandLine(new String[]{"system"}));
        assertTrue(Cli.isCommandLine(new String[]{"--settings", "s.json", "--json", "goals"}));
        assertTrue(Cli.isCommandLine(new String[]{"--json"}));
        assertTrue(Cli.isCommandLine(new String[]{"--settings", "s.json", "--json"}));
        assertFalse(Cli.isCommandLine(new String[]{"--settings", "s.json", "--self-test"}));  // the window's options
        assertFalse(Cli.isCommandLine(new String[]{"--settings", "s.json"}));
        assertTrue(Cli.isCommandLine(new String[]{"-h"}));
        assertEquals(0.5, Cli.days("12h"));
        assertEquals(14.0, Cli.days(" 2w "));
        assertEquals("1,234", CliCommands.g4(Json.parse("1234.5")));  // round half to even, as Python
        assertEquals("1,236", CliCommands.g4(Json.parse("1235.5")));
        assertEquals("1.235e+05", CliCommands.g4(Json.parse("123456")));
        assertEquals("-", CliCommands.g4(null));
        assertEquals("+5.0%", CliCommands.signedPct1(0.05));
        assertEquals("-12.3%", CliCommands.signedPct1(-0.123));
    }

    /** Runs with the TornadoVM stand-in: run, before/after, baseline, gate (exit 2 on regression), report, delete. */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void runCompareGateAndCleanUp() throws Exception {
        assumeTrue(Command.which("python3").isPresent(), "the fake TornadoVM launcher needs Python");
        Path sdk = Files.createDirectories(tmp.resolve("sdk/bin"));
        for (String f : List.of("devices_mixed.txt", "bytecodes.txt")) Files.copy(DATA.resolve(f), sdk.resolve(f));
        Files.copy(DATA.resolve("fake_tornado.py"), sdk.resolve("tornado.py"));
        Path settings = settings(tmp.resolve("sessions"));
        Path root = tmp.resolve("sdk");
        String[] app = {"--task", "s0.t0", "--", "-cp", "a.jar", "demo.Main", "512"};

        Out run = cli(settings, root, concat(new String[]{"run", "--target", "ptx:2:0"}, app));
        assertEquals(0, run.code, run.stderr);
        assertTrue(run.stdout.startsWith("completed: session "), run.stdout);
        assertTrue(run.stdout.contains("wall time ") && run.stdout.contains(" s (median of 1)"), run.stdout);
        String first = run.stdout.split("\\s+")[2];

        Out json = cli(settings, root, concat(new String[]{"--json", "run", "--target", "ptx:2:0", "--repeat", "2"}, app));
        JsonNode doc = json.json();
        assertEquals(1, doc.get("contract").asInt());
        assertEquals("completed", doc.get("session").get("status").asText());
        assertEquals(List.of("id", "name", "kind", "created", "status", "target", "tools", "config", "environment", "passes", "artifacts",
                "summaries", "children", "parent", "message", "project", "origin"), fields(doc.get("session")));
        assertEquals(List.of("contract", "session", "folder", "advice", "is_baseline"), fields(doc));
        String second = doc.get("session").get("id").asText();

        // a sweep can profile every value with a run goal; a compare goal still needs `compare` (own sessions folder)
        Path own = tmp.resolve("sweep-settings.json");
        Files.writeString(own, "{\"sessions_dir\": " + Json.compact(tmp.resolve("sweep-sessions").toString()) + "}");
        Out sweep = cli(own, root, "--json", "sweep", "--param", "kernel", "--values", "simd,tiled", "--target", "ptx:2:0",
                "--goal", "kernels", "--", "-cp", "a.jar", "demo.Main", "--kernel={kernel}");
        assertEquals(0, sweep.code, sweep.stdout + sweep.stderr);
        assertTrue(sweep.json().at("/session/tools").toString().contains("tornado-kernels"), sweep.stdout);
        Out wrong = cli(own, root, "--json", "sweep", "--param", "n", "--values", "1,2", "--target", "ptx:2:0",
                "--goal", "devices", "--", "-cp", "a.jar", "demo.Main", "{n}");
        assertEquals("goal-needs-command", wrong.json().path("error_code").asText(), wrong.stdout);

        Out opt = cli(own, root, "--json", "run", "--target", "ptx:2:0", "--tool-option", "nsight-systems.trace=cuda,nvtx,osrt",
                "--", "-cp", "a.jar", "demo.Main");
        assertEquals("cuda,nvtx,osrt", opt.json().at("/session/config/tool_options/nsight-systems/trace").asText(), opt.stdout + opt.stderr);
        Out badOpt = cli(own, root, "--json", "run", "--target", "ptx:2:0", "--tool-option", "jfr.settings=profile,filename=/tmp/x",
                "--", "-cp", "a.jar", "demo.Main");
        assertEquals(1, badOpt.code, badOpt.stdout);

        Out diff = cli(settings, root, "diff", first, second);
        assertEquals(0, diff.code, diff.stderr);
        assertTrue(diff.stdout.startsWith("Wall time (median)"), diff.stdout);
        assertTrue(diff.stdout.contains(" → "), diff.stdout);
        assertEquals(2, cli(settings, root, "diff", first, second, "--fail-above", "-1").code);

        // a run without a project: named after the application and the device
        assertEquals(first + " is now the baseline for cli · PTX 2:0 · NVIDIA GeForce RTX 3070 on PTX 2:0 · NVIDIA GeForce RTX 3070\n",
                cli(settings, root, "baseline", "set", first).stdout);
        assertEquals(first, cli(settings, root, "--json", "baseline", "show", second).json().get("baseline").asText());

        // the baseline was ten times faster and steady: this run is a regression
        Path baselineJson = tmp.resolve("sessions").resolve(first).resolve("session.json");
        com.fasterxml.jackson.databind.node.ObjectNode b = (com.fasterxml.jackson.databind.node.ObjectNode) Json.read(baselineJson);
        for (JsonNode p : b.get("passes")) {
            double w = p.get("wall_time_s").asDouble() / 10;
            ((com.fasterxml.jackson.databind.node.ObjectNode) p).put("wall_time_s", w);
            ((com.fasterxml.jackson.databind.node.ObjectNode) p).putArray("wall_times").add(w).add(w).add(w);
        }
        Json.write(baselineJson, b);
        Path report = tmp.resolve("gate.html"), zip = tmp.resolve("next.zip");
        Out gate = cli(settings, root, concat(new String[]{"--json", "gate", "--target", "ptx:2:0", "--baseline", first, "--report", report.toString(),
                "--save-baseline", zip.toString()}, app));
        assertEquals(2, gate.code, gate.stdout + gate.stderr);
        JsonNode g = gate.json();
        assertEquals(first, g.get("baseline").asText());
        assertTrue(g.get("regression").asBoolean());
        assertEquals(3, g.get("session").get("passes").get(0).get("wall_times").size());  // a gate measures at least three times
        assertTrue(Files.readString(report).contains("<html"));
        assertTrue(Files.size(zip) > 0);

        Out text = cli(settings, root, concat(new String[]{"gate", "--target", "ptx:2:0", "--baseline", zip.toString()}, app));
        assertTrue(text.code == 0 || text.code == 2, text.stderr);
        assertTrue(text.stdout.lines().count() >= 2, text.stdout);

        Out sessions = cli(settings, root, "--json", "sessions");
        assertEquals(4, sessions.json().get("sessions").size());
        Out dry = cli(settings, root, "sessions", "delete", first, "--dry-run");
        assertTrue(dry.stdout.endsWith("Would delete 1 session(s), " + dry.stdout.substring(dry.stdout.lastIndexOf(", ") + 2)), dry.stdout);
        Out noTty = cli(settings, root, "sessions", "delete", first);
        assertEquals("error: Add --yes to delete without asking (or --dry-run to see what would go).\n", noTty.stderr);
        Out deleted = cli(settings, root, "--json", "sessions", "delete", first, "--yes");
        assertEquals(0, deleted.code, deleted.stdout);
        assertEquals(List.of("contract", "delete", "keep", "count", "bytes", "deleted"), fields(deleted.json()));
        assertEquals(3, cli(settings, root, "--json", "sessions").json().get("sessions").size());
    }

    static List<String> fields(JsonNode n) {
        List<String> out = new ArrayList<>();
        n.fieldNames().forEachRemaining(out::add);
        return out;
    }

    static String[] concat(String[] a, String[] b) {
        String[] out = new String[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
