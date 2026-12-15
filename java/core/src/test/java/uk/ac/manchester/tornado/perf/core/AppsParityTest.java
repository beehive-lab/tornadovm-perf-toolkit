// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import uk.ac.manchester.tornado.perf.pulse.ProfileData;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** My apps: recipes, steps and the app's own metrics, against the expected results. */
class AppsParityTest {
    static final Path FIXTURES = Path.of(System.getProperty("user.dir")).resolve("src/test/resources/parity/apps");
    static final Path FAKE = Path.of(System.getProperty("user.dir")).resolve("../testdata/fake_jitllm.py").normalize();

    @TempDir
    Path tmp;

    static JsonNode norm(JsonNode n) throws Exception {
        return Json.MAPPER.readTree(Json.MAPPER.writeValueAsString(n));
    }

    @Test
    void stepsAndMetricsAsInPython() throws Exception {
        JsonNode expected = Json.read(FIXTURES.resolve("expected.json"));
        Apps.Recipe jitllm = Apps.loadRecipes(null).get("jitllm");
        Iterator<Map.Entry<String, JsonNode>> it = expected.fields();
        int n = 0;
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            String name = e.getKey();
            JsonNode c = e.getValue();
            if (c.has("steps")) {
                String profile = c.path("profile").asText(name);
                List<ProfileData.Execution> records = ProfileData.fromFile(FIXTURES.resolve(profile + ".profile.json")).records;
                JsonNode rules = c.path("recipe").asText().equals("jitllm") ? jitllm.steps() : c.path("rules");
                JsonNode dflt = c.path("recipe").asText().equals("jitllm") ? jitllm.stepsDefault() : c.path("default");
                assertEquals(norm(c.get("steps")), norm(AppMetrics.stepsAnalysis(records, rules, dflt)), name + " steps");
            }
            if (c.has("metrics")) {
                Path file = FIXTURES.resolve(name + (name.equals("log") ? ".metrics.txt" : ".metrics.json"));
                JsonNode actual = AppMetrics.jitllmMetrics(AppMetrics.readMetricsJson(Files.readString(file)));
                assertEquals(norm(c.get("metrics")), norm(actual), name + " metrics");
            }
            n++;
        }
        assertEquals(5, n);
    }

    @Test
    void recipeSettingsDefaultsAndProblems() throws Exception {
        Apps.Recipe recipe = Apps.loadRecipes(null).get("jitllm");
        assertEquals("jitLLM", recipe.name());
        assertEquals(List.of("overview", "detailed", "java"), ids(recipe));
        // the user's own recipe with the same id replaces the shipped one
        Path sessions = tmp.resolve("data/sessions");
        Files.createDirectories(Apps.userDir(sessions));
        Files.writeString(Apps.userDir(sessions).resolve("mine.toml"), "id = \"jitllm\"\nname = \"My jitLLM\"\n[depths.quick]\nname = \"Quick\"\n");
        assertEquals("My jitLLM", Apps.loadRecipes(sessions).get("jitllm").name());

        // files: smallest first; folders: the first candidate that has the launcher
        Path models = tmp.resolve("models");
        Files.createDirectories(models.resolve("sub"));
        Files.write(models.resolve("big.gguf"), new byte[2000]);
        Files.write(models.resolve("sub/small.gguf"), new byte[10]);
        Files.write(models.resolve(".hidden.gguf"), new byte[1]);
        ObjectNode file = Json.object().put("kind", "file").put("pick", "smallest");
        file.putArray("glob").add(models + "/*.gguf").add(models + "/*/*.gguf");
        assertEquals(List.of(models.resolve("sub/small.gguf").toRealPath().toString(), models.resolve("big.gguf").toRealPath().toString()),
                Apps.choices(file));
        assertTrue(Apps.defaultValue(file).endsWith("small.gguf"));
        file.put("pick", "largest");
        assertTrue(Apps.defaultValue(file).endsWith("big.gguf"));

        // a model that does not exist (not "": that picks the smallest model in ~/models, which a developer may have)
        Map<String, String> values = Apps.resolve(recipe, Json.object().put("home", tmp.toString()).put("max_new_tokens", "many")
                .put("model", tmp.resolve("no-such-model.gguf").toString()));  // built, not pasted: Windows paths have backslashes
        assertEquals("Explain in three sentences how a GPU runs a matrix multiplication.", values.get("prompt"));
        List<String> problems = Apps.check(recipe, values);
        assertTrue(problems.contains("jitLLM folder: " + tmp + " has no jitllm."), problems.toString());
        assertTrue(problems.stream().anyMatch(p -> p.startsWith("Model: ")), problems.toString());
        assertTrue(problems.contains("Tokens to generate: 'many' is not a whole number."), problems.toString());
        assertThrows(IllegalArgumentException.class, () -> Apps.traceConfig(recipe, "nope", null, null, "", Map.of()));
    }

    private static List<String> ids(Apps.Recipe r) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        r.depths().fieldNames().forEachRemaining(out::add);
        return out;
    }

    @Test
    void recordJitllmStandIn() throws Exception {
        assumeTrue(!Command.IS_WINDOWS, "POSIX launcher script");
        String python = Command.which("python3").map(Path::toString).orElse(null);
        assumeTrue(python != null, "the stand-in needs Python");
        Path home = tmp.resolve("repositories/jitLLM");
        Files.createDirectories(home);
        Path launcher = home.resolve("jitllm");
        Files.writeString(launcher, "#!/bin/sh\nexec " + python + " " + FAKE + " \"$@\"\n");
        launcher.toFile().setExecutable(true);
        Path model = tmp.resolve("small.gguf");
        Files.write(model, new byte[10]);

        SessionStore store = new SessionStore(tmp.resolve("Application Support/sessions"));
        Environment env = Environment.discover(new Settings());
        Apps.Recipe recipe = Apps.loadRecipes(store.root()).get("jitllm");
        JsonNode values = Json.parse("{\"home\": " + Json.compact(home.toString()) + ", \"model\": " + Json.compact(model.toString())
                + ", \"max_new_tokens\": \"5\", \"prompt\": \"one two three\"}");
        ObjectNode cfg = Apps.traceConfig(recipe, "overview", values, env, "", Map.of());
        assertEquals("app:jitllm", cfg.get("project").asText());
        Session s = Trace.start(new Runner(store), env, Trace.Config.fromJson(cfg), true);
        assertEquals(Session.COMPLETED, s.status(), s.message());
        String argv = String.join(" ", Json.strings(s.passes().get(0).get("command")));
        assertTrue(argv.contains("--profiler") && !argv.contains("{out}"), argv);
        assertEquals("app:jitllm", s.project());
        JsonNode app = s.summaries().get("app");
        assertEquals("jitLLM", app.get("name").asText());
        Map<String, JsonNode> rows = new java.util.HashMap<>();
        app.get("metrics").get("rows").forEach(r -> rows.put(r.get("metric").asText(), r));
        assertEquals(5.0, rows.get("Decode").get("value").asDouble());
        assertEquals(120.5, rows.get("Prefill").get("value").asDouble());
        Map<String, JsonNode> phases = new java.util.HashMap<>();
        app.get("steps").get("phases").forEach(p -> phases.put(p.get("phase").asText(), p));
        assertEquals(1, phases.get("prefill").get("steps").asInt());
        assertEquals(5, phases.get("decode").get("steps").asInt());
        assertEquals(160_000_000, phases.get("decode").get("first_ns").asDouble());
        assertEquals(4_000_000, phases.get("decode").get("median_ns").asDouble());
        assertFalse(app.has("notes"), app.toString());
    }
}
