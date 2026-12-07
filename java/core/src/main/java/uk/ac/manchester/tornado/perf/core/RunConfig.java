// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** What to launch and how (the same fields and JSON as the Python edition's RunConfig). */
public final class RunConfig {
    public String name = "run";
    public String mode = "classpath";  // classpath | file | jar | module | command | jmh
    public String javaFile = "";        // mode file: a .java (compiled by the toolkit) or .class file
    public String launcher = "tornado"; // tornado | java (java + TornadoVM's flags) | plain (java only)
    public String classpath = "", mainClass = "", jar = "", module = "", command = "";
    public List<String> appArgs = new ArrayList<>();
    public String argsStyle = "params";  // params: --params "..."; positional: after the main class
    public List<String> jvmOptions = new ArrayList<>();
    public List<String> deviceTasks = new ArrayList<>();
    public List<String> baselineArgs = new ArrayList<>();
    public String workingDir = "";
    public Map<String, String> env = new LinkedHashMap<>();
    public double timeoutS = 3600;
    public boolean combinePasses;
    public ObjectNode toolOptions = Json.object();
    public int repetitions = 1, warmupRuns = 0;
    /** Adaptive: launch more (up to this) until the mean is precise ({@link Runner#precise}); 0: off. */
    public int maxRepetitions = 0;
    public String project = "", sweepValue = "";
    public List<String> jmhArgs = new ArrayList<>();

    public static RunConfig fromJson(JsonNode n) {
        RunConfig c = new RunConfig();
        if (n == null || !n.isObject()) return c;
        c.name = text(n, "name", c.name);
        c.mode = text(n, "mode", c.mode);
        c.javaFile = text(n, "java_file", "");
        c.launcher = text(n, "launcher", c.launcher);
        c.classpath = text(n, "classpath", "");
        c.mainClass = text(n, "main_class", "");
        c.jar = text(n, "jar", "");
        c.module = text(n, "module", "");
        c.command = text(n, "command", "");
        c.appArgs = Json.strings(n.get("app_args"));
        c.argsStyle = text(n, "args_style", c.argsStyle);
        c.jvmOptions = Json.strings(n.get("jvm_options"));
        c.deviceTasks = Json.strings(n.get("device_tasks"));
        c.baselineArgs = Json.strings(n.get("baseline_args"));
        c.workingDir = text(n, "working_dir", "");
        if (n.path("env").isObject()) n.get("env").fields().forEachRemaining(e -> c.env.put(e.getKey(), e.getValue().asText()));
        c.timeoutS = n.path("timeout_s").asDouble(3600);
        c.combinePasses = n.path("combine_passes").asBoolean(false);
        if (n.path("tool_options").isObject()) c.toolOptions = (ObjectNode) n.get("tool_options").deepCopy();
        c.repetitions = Math.max(1, n.path("repetitions").asInt(1));
        c.warmupRuns = Math.max(0, n.path("warmup_runs").asInt(0));
        c.maxRepetitions = Math.max(0, n.path("max_repetitions").asInt(0));
        c.project = text(n, "project", "");
        c.sweepValue = text(n, "sweep_value", "");
        c.jmhArgs = Json.strings(n.get("jmh_args"));
        return c;
    }

    private static String text(JsonNode n, String f, String fallback) {
        JsonNode v = n.get(f);
        return v == null || v.isNull() ? fallback : v.asText();
    }

    public RunConfig copy() { return fromJson(toJson()); }

    public ObjectNode toJson() {
        ObjectNode o = Json.object();
        o.put("name", name).put("mode", mode).put("java_file", javaFile).put("launcher", launcher)
                .put("classpath", classpath).put("main_class", mainClass).put("jar", jar).put("module", module)
                .put("command", command);
        o.set("app_args", Json.toArray(appArgs));
        o.put("args_style", argsStyle);
        o.set("jvm_options", Json.toArray(jvmOptions));
        o.set("device_tasks", Json.toArray(deviceTasks));
        o.set("baseline_args", Json.toArray(baselineArgs));
        o.put("working_dir", workingDir);
        ObjectNode e = o.putObject("env");
        env.forEach(e::put);
        o.put("timeout_s", timeoutS).put("combine_passes", combinePasses);
        o.set("tool_options", toolOptions);
        o.put("repetitions", repetitions).put("warmup_runs", warmupRuns).put("max_repetitions", maxRepetitions).put("project", project)
                .put("sweep_value", sweepValue);
        o.set("jmh_args", Json.toArray(jmhArgs));
        return o;
    }
}
