// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.cli;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import uk.ac.manchester.tornado.perf.core.Command;
import uk.ac.manchester.tornado.perf.core.Json;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The --json contract as docs/CLI_CONTRACT.md states it: every command in its table is run against the stand-in
 * TornadoVM and its document has {@code "contract": 1} and every output field the table lists (fields may be added, never
 * removed). A command that cannot run here is in {@link #NOT_RUN} with the reason, so a new command is never left out
 * unnoticed.
 */
class CliContractTest {
    static final Path ROOT = CliTest.ROOT;
    static final Path DOC = ROOT.resolve("docs/CLI_CONTRACT.md");

    /** Commands of the table not run here, and why. */
    static final Map<String, String> NOT_RUN = Map.of(
            "app record", "needs an installed application with a recipe",
            "trace", "starts and stops a long-running program",
            "collect finish", "needs the recording the prepared program writes",
            "attach", "needs a running JVM",
            "remote", "needs a host reachable over SSH");

    @TempDir
    Path tmp;

    @BeforeEach
    void columns() { ArgParse.Parser.columns = 80; }

    @AfterEach
    void reset() { ArgParse.Parser.columns = 0; }

    /** {@code fields}: always there; {@code optional}: their note starts with "only" or "with". */
    record Row(String key, String command, List<String> fields, List<String> optional) {}

    /** The table's rows: the command (its words up to the first argument), and the top-level fields it lists. */
    static List<Row> rows() throws Exception {
        List<Row> rows = new ArrayList<>();
        boolean in = false;
        for (String line : Files.readAllLines(DOC)) {
            if (line.startsWith("| Command | Output fields |")) { in = true; continue; }
            if (!in) continue;
            if (!line.startsWith("|")) break;
            if (line.startsWith("|---")) continue;
            int split = splitCell(line);
            String command = line.substring(1, split).strip().replaceAll("^`|`$", "").replace("\\|", "|");
            String cell = line.substring(split + 1, line.lastIndexOf('|'));
            List<String> all = fields(cell), optional = new ArrayList<>();
            for (String f : all) if (Pattern.compile("`" + f + "` \\((only|with)\\b").matcher(cell).find()) optional.add(f);
            List<String> always = new ArrayList<>(all);
            always.removeAll(optional);
            rows.add(new Row(key(command), command, always, optional));
        }
        return rows;
    }

    /** The index of the '|' between the two cells (escaped bars inside the command are not cell borders). */
    static int splitCell(String line) {
        for (int i = 1; i < line.length(); i++) if (line.charAt(i) == '|' && line.charAt(i - 1) != '\\') return i;
        throw new IllegalArgumentException(line);
    }

    static String key(String command) {
        List<String> words = new ArrayList<>();
        for (String w : command.split("\\s+")) {
            if (w.isEmpty() || w.startsWith("-") || w.startsWith("[") || !w.equals(w.toLowerCase()) || w.contains("/")) break;
            words.add(w.split("\\|")[0]);
        }
        return String.join(" ", words);
    }

    static final Pattern FIELD = Pattern.compile("`([a-z_]+)`");

    /** Top-level fields: the backticked names before the first sentence end, outside parentheses; none for "as X" rows. */
    static List<String> fields(String cell) {
        String c = cell.strip();
        if (c.startsWith("as ") || c.startsWith("same as ")) return List.of();
        StringBuilder top = new StringBuilder();
        int depth = 0;
        for (int i = 0; i < c.length(); i++) {
            char ch = c.charAt(i);
            if (ch == '(') depth++;
            else if (ch == ')') depth--;
            else if (depth == 0 && (ch == ';' || (ch == '.' && (i + 1 == c.length() || c.charAt(i + 1) == ' ')))) break;
            else if (depth == 0) top.append(ch);
        }
        List<String> out = new ArrayList<>();
        Matcher m = FIELD.matcher(top);
        while (m.find()) out.add(m.group(1));
        return out;
    }

    record Out(int code, String stdout, String stderr) {
        JsonNode json() { return Json.parse(stdout); }
    }

    Path settings, sdk;

    Out cli(String... args) {
        List<String> argv = new ArrayList<>(List.of("--settings", settings.toString(), "--tornado-sdk", sdk.toString(), "--json"));
        argv.addAll(List.of(args));
        ByteArrayOutputStream o = new ByteArrayOutputStream(), e = new ByteArrayOutputStream();
        int code = Cli.run(argv.toArray(String[]::new), new PrintStream(o, true, StandardCharsets.UTF_8), new PrintStream(e, true, StandardCharsets.UTF_8));
        return new Out(code, o.toString(StandardCharsets.UTF_8), e.toString(StandardCharsets.UTF_8));
    }

    static String[] with(String[] a, String... b) {
        String[] out = new String[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    @Test
    void theTableIsReadAsWritten() throws Exception {
        List<Row> rows = rows();
        assertTrue(rows.size() > 25, rows.toString());
        Row run = rows.stream().filter(r -> r.key().equals("run")).findFirst().orElseThrow();
        assertEquals(List.of("session", "folder", "advice", "is_baseline"), run.fields());
        assertEquals(List.of("diff"), run.optional());
        Row diff = rows.stream().filter(r -> r.key().equals("diff")).findFirst().orElseThrow();
        assertEquals(List.of("diff"), diff.fields());  // the sentences after it describe its parts
        assertEquals(List.of(), rows.stream().filter(r -> r.key().equals("rerun")).findFirst().orElseThrow().fields());
        assertEquals("baseline set", rows.stream().filter(r -> r.command().startsWith("baseline")).findFirst().orElseThrow().key());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void everyCommandGivesTheFieldsTheContractLists() throws Exception {
        assumeTrue(Command.which("python3").isPresent(), "the stand-in TornadoVM launcher needs Python");
        Path bin = Files.createDirectories(tmp.resolve("sdk/bin"));
        for (String f : List.of("devices_mixed.txt", "bytecodes.txt")) Files.copy(CliTest.DATA.resolve(f), bin.resolve(f));
        Files.copy(CliTest.DATA.resolve("fake_tornado.py"), bin.resolve("tornado.py"));
        sdk = tmp.resolve("sdk");
        settings = tmp.resolve("settings.json");
        Files.writeString(settings, "{\"sessions_dir\": " + Json.compact(tmp.resolve("sessions").toString()) + "}");
        String[] app = {"--task", "s0.t0", "--", "-cp", "a.jar", "demo.Main", "512"};

        Map<String, Out> got = new LinkedHashMap<>();
        got.put("system", cli("system"));
        got.put("goals", cli("goals"));
        // an empty home folder: a machine that has jitLLM would list no problems, and their path would look gone
        String home = System.getProperty("user.home");
        System.setProperty("user.home", Files.createDirectories(tmp.resolve("home")).toString());
        try {
            got.put("app list", cli("app", "list"));
        } finally {
            System.setProperty("user.home", home);
        }
        Path proj = Files.createDirectories(tmp.resolve("proj"));
        got.put("project create", cli("project", "create", proj.toString(), "--name", "p", "--no-build-tool"));
        String project = got.get("project create").json().at("/project/id").asText();
        got.put("project list", cli("project", "list"));
        got.put("project show", cli("project", "show", project));
        String first = cli(with(new String[]{"run", "--target", "ptx:2:0"}, app)).json().at("/session/id").asText();
        got.put("run", cli(with(new String[]{"run", "--target", "ptx:2:0"}, app)));
        String second = got.get("run").json().at("/session/id").asText();
        got.put("compare", cli(with(new String[]{"compare", "--target", "ptx:2:0", "--target", "opencl:1:0"}, app)));
        got.put("sweep", cli("sweep", "--param", "n", "--values", "1,2", "--target", "ptx:2:0", "--", "-cp", "a.jar", "demo.Main", "{n}"));
        got.put("rerun", cli("rerun", first));
        got.put("collect prepare", cli("collect", "prepare", "later"));
        got.put("jvms", cli("jvms"));
        got.put("baseline set", cli("baseline", "set", first));
        got.put("report", cli("report", first, "--html", tmp.resolve("r.html").toString()));
        Path zip = tmp.resolve("baseline.zip");
        got.put("gate", cli(with(new String[]{"gate", "--target", "ptx:2:0", "--baseline", first, "--save-baseline", zip.toString()}, app)));
        got.put("advise", cli("advise", first));
        got.put("diff", cli("diff", first, second));
        Path jmh = CliTest.ROOT.resolve("java/core/src/test/resources/parity/vendor/files/jmh.json");
        got.put("import", cli("import", jmh.toString(), "--tool", "jmh"));
        got.put("gate --report", cli(with(new String[]{"gate", "--target", "ptx:2:0", "--baseline", first, "--report",
                tmp.resolve("g.html").toString()}, app)));
        got.put("sessions", cli("sessions"));
        got.put("sessions delete", cli("sessions", "delete", second, "--yes"));
        got.put("validate", cli(with(new String[]{"validate", "--out", tmp.resolve("v").toString(), "--tool", "tornado-profiler"}, app)));
        got.put("hwcheck", cli("hwcheck", "--check", "devices", "--out", tmp.resolve("h").toString()));
        got.put("agent tools", cli("agent", "tools"));
        got.put("agent call", cli("agent", "call", "goals", "{}"));

        List<String> problems = new ArrayList<>();
        TreeSet<String> documented = new TreeSet<>();
        for (Row row : rows()) {
            documented.add(row.key());
            if (NOT_RUN.containsKey(row.key())) continue;
            Out out = got.get(row.key());
            if (out == null) {
                problems.add(row.key() + ": in the contract but not run by this test (run it, or add it to NOT_RUN with the reason)");
                continue;
            }
            JsonNode doc;
            try {
                doc = out.json();
            } catch (RuntimeException e) {
                problems.add(row.key() + ": not one JSON document (exit " + out.code() + "): " + out.stdout() + out.stderr());
                continue;
            }
            if (doc.path("contract").asInt() != 1) problems.add(row.key() + ": no \"contract\": 1");
            if (doc.has("error")) {
                problems.add(row.key() + ": error " + doc.path("error_code").asText() + ": " + doc.path("error").asText());
                continue;
            }
            for (String f : row.fields()) if (!doc.has(f)) problems.add(row.key() + ": no field " + f + " (has " + CliTest.fields(doc) + ")");
            // the optional fields, where this test gives their case
            if (row.key().equals("run")) {
                String[] again = with(new String[]{"run", "--target", "ptx:2:0", "--project", project}, app);
                cli(again);
                JsonNode next = cli(again).json();
                if (!next.path("diff").path("against").asText().equals("previous")) {
                    problems.add("run: no diff against the previous run of the same project: " + next);
                }
            }
            if (row.key().equals("gate")) {
                for (String f : List.of("diff", "saved_baseline")) if (!doc.has(f)) problems.add("gate: no field " + f + " with a baseline and --save-baseline");
                if (!got.get("gate --report").json().has("report")) problems.add("gate: no field report with --report");
            }
        }
        for (String k : NOT_RUN.keySet()) if (!documented.contains(k)) problems.add(k + ": in NOT_RUN but no longer in the contract");
        for (String k : got.keySet()) {
            if (!documented.contains(k) && !k.contains(" --")) problems.add(k + ": run here but not in the contract's table");
        }
        problems.addAll(ContractSnapshot.check(got.entrySet().stream()
                .filter(e -> !e.getKey().contains(" --"))
                .collect(LinkedHashMap<String, JsonNode>::new, (m, e) -> m.put(e.getKey(), e.getValue().json()), Map::putAll)));
        assertEquals(List.of(), problems);
    }
}
