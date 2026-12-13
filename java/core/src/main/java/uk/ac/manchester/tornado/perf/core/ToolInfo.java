// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * What the toolkit knows about each data source in one place: its layer, how the advisor and the checks may use its
 * results, and its order on the System page. Detection is in {@link Tools}, what a run adds and collects in an
 * {@link Adapters.Adapter}, which targets it works with in compat/matrix.toml, and how to install it in
 * compat/install_help.toml. Adding a profiler: see CONTRIBUTING.md.
 *
 * @param id           the tool id (matrix.toml, sessions, --tool)
 * @param layer        tornadovm, jvm or device (the System page groups by it)
 * @param shortName    the name in findings' texts (e.g. "Nsight Systems")
 * @param kernelTimes  records the time of each device kernel (summary "kernels"): the advisor, correlation and the
 *                     matrix check read it
 * @param deviceGoal   a device-level profiler the "kernels" goal can add for the target's vendor
 * @param crossCheck   hwcheck compares its kernel times with TornadoVM's profiler
 */
public record ToolInfo(String id, String layer, String shortName, boolean kernelTimes, boolean deviceGoal, boolean crossCheck) {
    /** In the order of the System page. JMH is a data source too, but has no card there. */
    public static final List<ToolInfo> ALL = List.of(
            new ToolInfo("tornado-profiler", "tornadovm", "TornadoVM profiler", false, false, false),
            new ToolInfo("tornado-bytecodes", "tornadovm", "bytecode log", false, false, false),
            new ToolInfo("tornado-kernels", "tornadovm", "generated kernels", false, false, false),
            new ToolInfo("jfr", "jvm", "JFR", false, false, false),
            new ToolInfo("async-profiler", "jvm", "async-profiler", false, false, false),
            new ToolInfo("nsight-systems", "device", "Nsight Systems", true, true, true),
            new ToolInfo("vtune", "device", "VTune", true, true, false),
            new ToolInfo("uprof", "device", "uProf", false, true, false),
            new ToolInfo("rgp", "device", "RGP", false, false, false),
            new ToolInfo("rocprofv3", "device", "rocprofv3", true, true, true),
            new ToolInfo("perf", "device", "perf", false, true, false));

    static final Map<String, ToolInfo> BY_ID = new LinkedHashMap<>();

    static {
        for (ToolInfo t : ALL) BY_ID.put(t.id, t);
    }

    public static ToolInfo get(String id) { return BY_ID.get(id); }

    /** The ids of the tools that match, in the System page's order. */
    public static List<String> ids(Predicate<ToolInfo> which) { return ALL.stream().filter(which).map(ToolInfo::id).toList(); }

    /** The ids of every tool, in the System page's order. */
    public static List<String> ids() { return ids(t -> true); }

    /** Tools that record each device kernel's time. */
    public static List<String> kernelTimeTools() { return ids(ToolInfo::kernelTimes); }

    /** The name a finding uses for a tool (its id when unknown). */
    public static String shortName(String id) {
        ToolInfo t = BY_ID.get(id);
        return t == null ? id : t.shortName;
    }
}
