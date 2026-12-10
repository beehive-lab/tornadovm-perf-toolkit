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

/** Run configurations of the agent API: from a tool's arguments, a project or a session, and what they cost in launches. */
final class AgentConfigs {
    private AgentConfigs() {}

    static ObjectNode job(int total, String command) {
        ObjectNode j = Json.object();
        j.put("total", total).put("started", System.currentTimeMillis());
        if (command != null) j.put("command", command);
        return j;
    }

    static RunConfig projectConfig(ObjectNode p) {
        RunConfig cfg = RunConfig.fromJson(p.path("config"));
        cfg.project = p.path("id").asText();
        if (cfg.name.isEmpty() || cfg.name.equals("run")) cfg.name = p.path("name").asText();
        return cfg;
    }

    static ObjectNode toolOptions(JsonNode options) {
        try {
            return ToolOptions.check(options);
        } catch (IllegalArgumentException e) {
            throw new AgentError("invalid-argument", e.getMessage()).valid(ToolOptions.validOptions());
        }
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

    static Set<String> goalIds() {
        Set<String> ids = new LinkedHashSet<>();
        Goals.GOALS.forEach(g -> ids.add(g.id()));
        return ids;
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
}
