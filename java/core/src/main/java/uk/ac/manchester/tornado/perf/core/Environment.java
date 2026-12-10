// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/** Everything discovered on this machine, and the tool cards of the System page. */
public final class Environment {
    public final Probes.Hardware hardware;
    public final Probes.TornadoInstall tornado;
    public final Probes.JdkInfo jdk;
    public final Map<String, Tools.Status> tools;

    public Environment(Probes.Hardware hardware, Probes.TornadoInstall tornado, Probes.JdkInfo jdk, Map<String, Tools.Status> tools) {
        this.hardware = hardware;
        this.tornado = tornado;
        this.jdk = jdk;
        this.tools = tools;
    }

    public static Environment discover(Settings settings) {
        Probes.Hardware hw = Probes.detectHardware();
        Probes.JdkInfo jdk = Probes.detectJdk(settings.javaHome);
        Probes.TornadoInstall tornado = Probes.detectTornado(settings.tornadoSdk, jdk.home()); // with the JDK it reports
        return new Environment(hw, tornado, jdk, Tools.detectAll(hw.os(), jdk, tornado.found, settings.toolPaths));
    }

    /** TornadoVM devices plus the plain-Java baseline. */
    public List<Target> targets() {
        List<Target> out = new ArrayList<>(tornado.targets);
        out.add(Target.JAVA_BASELINE);
        return out;
    }

    public Target target(String key) {
        return targets().stream().filter(t -> t.key().equals(key)).findFirst().orElse(null);
    }

    public ObjectNode toJson() {
        ObjectNode o = Json.object();
        o.set("hardware", hardware.toJson());
        o.set("tornado", tornado.toJson());
        o.set("jdk", jdk.toJson());
        ObjectNode t = o.putObject("tools");
        tools.forEach((k, v) -> t.set(k, v.toJson()));
        ArrayNode targets = o.putArray("targets");
        targets().forEach(x -> targets.add(x.toJson()));
        return o;
    }

    static final List<String> TOOL_ORDER = List.of("tornado-profiler", "tornado-bytecodes", "tornado-kernels", "jfr",
            "async-profiler", "nsight-systems", "vtune", "uprof", "rgp", "rocprofv3", "perf");
    static final Map<String, String> TOOL_LAYER = Map.ofEntries(Map.entry("tornado-profiler", "tornadovm"),
            Map.entry("tornado-bytecodes", "tornadovm"), Map.entry("tornado-kernels", "tornadovm"), Map.entry("jfr", "jvm"),
            Map.entry("async-profiler", "jvm"), Map.entry("nsight-systems", "device"), Map.entry("vtune", "device"),
            Map.entry("uprof", "device"), Map.entry("rgp", "device"), Map.entry("rocprofv3", "device"), Map.entry("perf", "device"));

    /** One card per tool: ready / partial / incompatible / not_installed, with per-target reasons. */
    public ArrayNode availability() {
        Map<String, String> names = Tools.names();
        ArrayNode cards = Json.array();
        for (String id : TOOL_ORDER) {
            Tools.Status status = tools.getOrDefault(id, new Tools.Status(id, names.getOrDefault(id, id), false));
            ArrayNode perTarget = Json.array();
            Set<String> devStatuses = new TreeSet<>(), allStatuses = new TreeSet<>();
            List<String> good = new ArrayList<>(), part = new ArrayList<>(), reasons = new ArrayList<>();
            for (Target t : targets()) {
                Compat.Support s = Compat.evaluate(id, t, hardware.os(), hardware.cpuVendor());
                ObjectNode row = perTarget.addObject();
                row.put("key", t.key()).put("label", t.label());
                row.set("support", s.toJson());
                allStatuses.add(s.status());
                if (!t.key().equals(Target.JAVA_BASELINE.key())) devStatuses.add(s.status());
                if (s.status().equals("supported")) good.add(t.label());
                if (s.status().equals("partial")) part.add(t.label());
                if (!s.reason().isEmpty()) reasons.add(s.reason());
            }
            Set<String> statuses = devStatuses.isEmpty() ? allStatuses : devStatuses;
            String state = !status.installed ? "not_installed" : statuses.contains("supported") ? "ready"
                    : statuses.contains("partial") ? "partial" : "incompatible";
            String summary = switch (state) {
                case "not_installed" -> "Not installed. " + String.join(" ", status.notes);
                case "incompatible" -> reasons.isEmpty() ? "Not compatible with any detected device."
                        : new TreeSet<>(reasons).first();
                case "partial" -> (part.isEmpty() ? "Partial support only." : "Partial support: " + String.join(", ", part))
                        + (good.isEmpty() ? "" : "; full support: " + String.join(", ", good));
                default -> good.isEmpty() ? "Partial support only." : "Full support: " + String.join(", ", good);
            };
            ObjectNode card = cards.addObject();
            card.put("id", id).put("name", status.name).put("layer", TOOL_LAYER.get(id)).put("state", state);
            card.set("status", status.toJson());
            card.set("targets", perTarget);
            card.set("install", Compat.installHelp(id));
            card.put("summary", summary);
        }
        return cards;
    }

    public static String joinKeys(List<Target> targets) {
        return targets.stream().map(Target::key).collect(Collectors.joining(","));
    }
}
