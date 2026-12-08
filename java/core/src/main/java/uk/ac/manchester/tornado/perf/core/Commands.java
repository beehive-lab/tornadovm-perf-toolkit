// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/** The tornado-perf command line for a profile set up in the app ("Copy as command"); a port of commands.py. */
public final class Commands {
    private Commands() {}

    static String text(JsonNode n, String f, String fallback) {
        JsonNode v = n == null ? null : n.get(f);
        return v == null || v.isNull() ? fallback : v.asText();
    }

    static boolean truthy(JsonNode n, String f) {
        JsonNode v = n == null ? null : n.get(f);
        if (v == null || v.isNull()) return false;
        if (v.isBoolean()) return v.asBoolean();
        if (v.isNumber()) return v.asDouble() != 0;
        if (v.isTextual()) return !v.asText().isEmpty();
        return !v.isEmpty();
    }

    /** str(value) as Python prints it (a list as its repr). */
    static String str(JsonNode v) {
        if (v == null || v.isNull()) return "";
        if (v.isTextual()) return v.asText();
        if (v.isArray() || v.isObject()) return PyFormat.repr(Json.MAPPER.convertValue(v, Object.class));
        return v.isFloatingPointNumber() ? PyFormat.floatRepr(v.asDouble()) : v.asText();
    }

    /** Arguments after tornado-perf for Java code: run / compare / sweep. */
    public static List<String> codeArgs(String mode, JsonNode cfg, List<String> targets, String goal, List<String> tools, JsonNode sweep) {
        String command = switch (mode) {
            case "run", "compare", "sweep" -> mode;
            default -> throw new IllegalArgumentException("Unknown mode '" + mode + "'");
        };
        List<String> args = new ArrayList<>(List.of(command));
        for (String t : targets) args.addAll(List.of("--target", t));
        boolean custom = goal == null || goal.isEmpty() || goal.equals("custom");
        if (!custom) args.addAll(List.of("--goal", goal));
        if (custom && tools != null) for (String t : tools) args.addAll(List.of("--tool", t));
        if (sweep != null && !sweep.isNull() && !sweep.isEmpty()) {
            args.addAll(List.of("--param", truthy(sweep, "parameter") ? text(sweep, "parameter", "size") : "size", "--values", str(sweep.get("values"))));
            String where = text(sweep, "where", "arg");
            if (!where.equals("arg")) args.addAll(List.of("--where", where, "--template", text(sweep, "template", "")));
        }
        for (String task : Json.strings(cfg.get("device_tasks"))) args.addAll(List.of("--task", task));
        for (String opt : Json.strings(cfg.get("jvm_options"))) args.add("--jvm=" + opt);
        int repetitions = truthy(cfg, "repetitions") ? cfg.get("repetitions").asInt() : 1;
        if (repetitions > 1) args.addAll(List.of("--repeat", str(cfg.get("repetitions"))));
        int maxRepetitions = truthy(cfg, "max_repetitions") ? cfg.get("max_repetitions").asInt() : 0;
        if (maxRepetitions > repetitions) args.addAll(List.of("--max-repeat", str(cfg.get("max_repetitions"))));
        int warmup = truthy(cfg, "warmup_runs") ? cfg.get("warmup_runs").asInt() : 0;
        if (warmup > 0) args.addAll(List.of("--warmup", str(cfg.get("warmup_runs"))));
        if ("positional".equals(text(cfg, "args_style", ""))) args.add("--positional");
        String launcher = text(cfg, "launcher", "");
        if (launcher.equals("java") || launcher.equals("plain")) args.addAll(List.of("--launcher", launcher));
        if (truthy(cfg, "combine_passes")) args.add("--combine");
        if (cfg.path("tool_options").isObject() && !cfg.path("tool_options").isEmpty()) args.addAll(ToolOptions.toArguments(cfg.get("tool_options")));
        for (String a : Json.strings(cfg.get("baseline_args"))) args.add("--baseline-arg=" + a);
        if (truthy(cfg, "project")) {  // the project's saved application setup
            args.addAll(List.of("--project", text(cfg, "project", "")));
            return args;
        }
        String m = text(cfg, "mode", "");
        if (m.equals("jmh")) {
            args.addAll(List.of("--jmh", text(cfg, "jar", ""), "--"));
            args.addAll(Json.strings(cfg.get("jmh_args")));
            return args;
        }
        List<String> app = new ArrayList<>();
        if (m.equals("file")) {
            args.addAll(List.of("--", text(cfg, "java_file", "")));
            args.addAll(Json.strings(cfg.get("app_args")));
            return args;
        }
        if (m.equals("jar")) app.addAll(List.of("-jar", text(cfg, "jar", "")));
        else if (m.equals("module")) app.addAll(List.of("-m", text(cfg, "module", "")));
        else {
            if (truthy(cfg, "classpath")) app.addAll(List.of("-cp", text(cfg, "classpath", "")));
            app.add(text(cfg, "main_class", ""));
        }
        args.add("--");
        args.addAll(app);
        args.addAll(Json.strings(cfg.get("app_args")));
        return args;
    }

    public static List<String> appArgs(JsonNode trace, String goal, List<String> sources) {
        List<String> args = new ArrayList<>(List.of("trace", "--name", truthy(trace, "name") ? text(trace, "name", "") : "trace"));
        if (goal != null && !goal.isEmpty() && !goal.equals("custom")) args.addAll(List.of("--goal", goal));
        else {
            List<String> s = sources != null && !sources.isEmpty() ? sources : Json.strings(trace.get("sources"));
            for (String x : s) args.addAll(List.of("--source", x));
        }
        if (truthy(trace, "working_dir")) args.addAll(List.of("--cwd", text(trace, "working_dir", "")));
        if (truthy(trace, "shell")) args.add("--shell");
        String ready = text(trace, "ready", "none");
        if (List.of("url", "port", "log").contains(ready)) args.addAll(List.of("--ready-" + ready, str(trace.get("ready_value"))));
        if (truthy(trace, "workload")) args.addAll(List.of("--workload", text(trace, "workload", "")));
        String stop = text(trace, "stop", "exit");
        if (!stop.equals("exit")) {
            args.addAll(List.of("--stop", stop));
            if (stop.equals("after-time")) args.addAll(List.of("--duration", trace.has("stop_after_s") ? str(trace.get("stop_after_s")) : "60"));
        }
        args.addAll(List.of("--command", text(trace, "command", "")));
        return args;
    }

    public static List<String> jvmArgs(long pid, String goal, List<String> tools, double duration) {
        List<String> args = new ArrayList<>(List.of("attach", "--pid", String.valueOf(pid), "--duration", String.valueOf((long) duration)));
        if (goal != null && !goal.isEmpty() && !goal.equals("custom")) {
            args.addAll(List.of("--goal", goal));
            return args;
        }
        if (tools != null) for (String t : tools) args.addAll(List.of("--tool", t));
        return args;
    }

    /** The full command: local, or through `remote HOST` for a GPU server. */
    public static String commandLine(List<String> args, String host, boolean windows) {
        List<String> all = new ArrayList<>(List.of("tornado-perf"));
        if (host != null && !host.isEmpty()) all.addAll(List.of("remote", host));
        all.addAll(args);
        return windows ? list2cmdline(all) : Shell.join(all);
    }

    /** subprocess.list2cmdline: the quoting the Windows C runtime understands. */
    static String list2cmdline(List<String> args) {
        StringBuilder out = new StringBuilder();
        for (String arg : args) {
            if (out.length() > 0) out.append(' ');
            boolean quote = arg.isEmpty() || arg.contains(" ") || arg.contains("\t");
            if (quote) out.append('"');
            int backslashes = 0;
            for (char c : arg.toCharArray()) {
                if (c == '\\') backslashes++;
                else if (c == '"') {
                    out.append("\\".repeat(backslashes * 2)).append("\\\"");
                    backslashes = 0;
                } else {
                    out.append("\\".repeat(backslashes)).append(c);
                    backslashes = 0;
                }
            }
            out.append("\\".repeat(quote ? backslashes * 2 : backslashes));
            if (quote) out.append('"');
        }
        return out.toString();
    }
}
