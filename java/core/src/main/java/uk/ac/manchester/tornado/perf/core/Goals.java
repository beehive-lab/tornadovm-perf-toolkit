// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/** Goals: what the user wants to find out; a goal decides what is recorded (as in the Python edition). */
public final class Goals {
    private Goals() {}

    public record Goal(String id, String name, String question, String description, List<String> targets, String mode,
                       List<String> code, List<String> app, List<String> jvm) {
        public ObjectNode toJson() {
            ObjectNode o = Json.object();
            o.put("id", id).put("name", name).put("question", question).put("description", description);
            o.set("targets", Json.toArray(targets));
            o.put("mode", mode);
            o.set("code", Json.toArray(code));
            o.set("app", Json.toArray(app));
            o.set("jvm", Json.toArray(jvm));
            return o;
        }
    }

    public static final List<String> DEVICE_TOOLS = List.of("nsight-systems", "vtune", "uprof", "rocprofv3", "perf");

    public static final List<Goal> GOALS = List.of(
            new Goal("quick", "Quick check", "Is it running on the accelerator, and what should I look at?",
                    "TornadoVM profiler and JFR. The findings recommend the next goal.", List.of("code", "app", "jvm"), "run",
                    List.of("tornado-profiler", "jfr"), List.of("tornado-profiler", "jfr"), List.of("jfr")),
            new Goal("breakdown", "Where does the time go?", "Kernels, data transfers, dispatch or compilation?",
                    "TornadoVM profiler and bytecode log: time per task, transfers and allocations over time.", List.of("code", "app"), "run",
                    List.of("tornado-profiler", "tornado-bytecodes"), List.of("tornado-profiler", "tornado-bytecodes"), List.of()),
            new Goal("devices", "Which device?", "Plain Java, the multi-core CPU or a GPU: where should it run?",
                    "Runs on every selected device and compares speedups and time breakdowns.", List.of("code"), "compare",
                    List.of("tornado-profiler"), List.of(), List.of()),
            new Goal("size", "From which input size?", "When does the GPU start to pay off?",
                    "Sweeps input sizes on the selected devices and finds the crossover points.", List.of("code"), "sweep",
                    List.of("tornado-profiler"), List.of(), List.of()),
            new Goal("kernels", "Why is this kernel slow?", "Occupancy, stalls, memory bandwidth, precision.",
                    "Generated kernels plus the vendor profiler for the device (Nsight Systems, VTune, uProf, rocprofv3).",
                    List.of("code", "app"), "run", List.of("tornado-profiler", "tornado-kernels", "@device"),
                    List.of("tornado-profiler", "tornado-kernels"), List.of()),
            new Goal("java", "Java side", "Hot methods, GC, JIT and threads waiting for the GPU.", "JFR and async-profiler on the host side.",
                    List.of("code", "app", "jvm"), "run", List.of("jfr", "async-profiler"), List.of("jfr"), List.of("jfr", "async-profiler")),
            new Goal("energy", "Energy", "Which device uses the least energy?", "Runs on every selected device; power from NVML / Level Zero, energy per run.",
                    List.of("code"), "compare", List.of("tornado-profiler"), List.of(), List.of()),
            new Goal("custom", "Custom", "Choose the data sources yourself.", "Advanced: pick every tool by hand.",
                    List.of("code", "app", "jvm"), "run", List.of(), List.of(), List.of()));

    public static Goal get(String id) {
        return GOALS.stream().filter(g -> g.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown goal " + PyFormat.repr(id) + "; choose one of "
                        + String.join(", ", GOALS.stream().map(Goal::id).toList())));
    }

    /** Data sources a goal records for a target kind; @device = an installed vendor profiler for the targets. */
    public static List<String> tools(String goalId, String kind, Environment env, List<Target> targets, List<String> custom) {
        Goal g = get(goalId);
        if (!g.targets().contains(kind)) throw new IllegalArgumentException("The goal '" + g.name() + "' is not available for this kind of target.");
        if (g.id().equals("custom")) return custom == null ? List.of() : custom;
        List<String> wanted = switch (kind) { case "app" -> g.app(); case "jvm" -> g.jvm(); default -> g.code(); };
        List<String> out = new ArrayList<>();
        for (String tool : wanted) {
            if (tool.equals("@device")) {
                if (env == null || targets == null) continue;
                for (String vendor : DEVICE_TOOLS) {
                    Tools.Status s = env.tools.get(vendor);
                    if (s != null && s.installed && targets.stream().anyMatch(t ->
                            Compat.evaluate(vendor, t, env.hardware.os(), env.hardware.cpuVendor()).status().equals("supported"))) {
                        out.add(vendor);
                        break;
                    }
                }
                continue;
            }
            if (env != null) {
                Tools.Status s = env.tools.get(tool);
                if (s == null || !s.installed) continue;
            }
            out.add(tool);
        }
        return out;
    }

    static boolean powerCapable(Target t) {
        return List.of("ptx", "cuda", "spirv").contains(t.backend) || (t.backend.equals("opencl") && t.vendor.equals("nvidia"));
    }

    /** What a goal can deliver on this machine: available, note. */
    public static ObjectNode availability(String goalId, Environment env) {
        ObjectNode o = Json.object();
        o.put("available", true).put("note", "");
        if (env == null) return o;
        List<Target> devices = env.targets().stream().filter(t -> !t.backend.equals("java")).toList();
        if (goalId.equals("energy") && devices.stream().noneMatch(Goals::powerCapable)) {
            return o.put("available", false).put("note", "Needs power readings, which TornadoVM gets from NVIDIA GPUs (NVML) and Intel GPUs "
                    + "(SPIR-V, Level Zero); not on this machine (e.g. Apple Metal).");
        }
        if ((goalId.equals("devices") || goalId.equals("size")) && devices.isEmpty()) {
            return o.put("available", false).put("note", "Needs TornadoVM devices: set the TornadoVM SDK in Settings.");
        }
        if (goalId.equals("kernels")) {
            List<String> vendor = DEVICE_TOOLS.stream().filter(v -> env.tools.get(v) != null && env.tools.get(v).installed
                    && devices.stream().anyMatch(t -> !Compat.evaluate(v, t, env.hardware.os(), env.hardware.cpuVendor()).status().equals("unsupported"))).toList();
            return o.put("note", vendor.isEmpty() ? "Generated kernel code only: no vendor profiler for these devices here (Nsight Systems on "
                    + "NVIDIA, VTune on Intel, rocprofv3/uProf on AMD; none for Apple Metal yet)." : "Generated kernels plus " + String.join(", ", vendor) + ".");
        }
        if (goalId.equals("devices") && devices.size() == 1) {
            return o.put("note", "One TornadoVM device here (" + devices.get(0).label() + "): compared with plain Java.");
        }
        return o;
    }
}
