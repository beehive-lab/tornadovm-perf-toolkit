// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Detection of external profiling tools (run as separate programs, never bundled). */
public final class Tools {
    private Tools() {}

    public static final class Status {
        public final String id, name;
        public boolean installed;
        public String version = "", path = "";
        public final List<String> notes = new ArrayList<>();

        public Status(String id, String name, boolean installed) {
            this.id = id;
            this.name = name;
            this.installed = installed;
        }

        public ObjectNode toJson() {
            ObjectNode o = Json.object();
            o.put("id", id).put("name", name).put("installed", installed).put("version", version).put("path", path);
            o.set("notes", Json.toArray(notes));
            return o;
        }
    }

    record Spec(String id, String name, List<String> executables, Map<String, List<String>> searchDirs,
                List<String> versionArgs, List<String> osSupport) {}

    private static final String HOME = System.getProperty("user.home");
    private static final String PF = Optional.ofNullable(System.getenv("ProgramFiles")).orElse("C:\\Program Files");
    private static final String PF86 = Optional.ofNullable(System.getenv("ProgramFiles(x86)")).orElse("C:\\Program Files (x86)");
    private static final List<String> ALL = List.of("linux", "windows", "macos");

    static final List<Spec> SPECS = List.of(
            new Spec("nsight-systems", "NVIDIA Nsight Systems", List.of("nsys"), Map.of(
                    "linux", List.of("/opt/nvidia/nsight-systems/*/bin", "/usr/local/cuda/bin",
                            "/usr/local/cuda/nsight-systems-*/bin", "/opt/nvidia/nsight-systems-cli/*/bin"),
                    "windows", List.of(PF + "\\NVIDIA Corporation\\Nsight Systems *\\target-windows-x64"),
                    "macos", List.of("/Applications/NVIDIA Nsight Systems.app/Contents/MacOS")), List.of("--version"), ALL),
            new Spec("vtune", "Intel VTune Profiler", List.of("vtune"), Map.of(
                    "linux", List.of("/opt/intel/oneapi/vtune/latest/bin64", HOME + "/intel/oneapi/vtune/latest/bin64",
                            "/opt/intel/oneapi/vtune/*/bin64"),
                    "windows", List.of(PF86 + "\\Intel\\oneAPI\\vtune\\latest\\bin64", PF + "\\Intel\\oneAPI\\vtune\\latest\\bin64")),
                    List.of("--version"), List.of("linux", "windows")),
            new Spec("rgp", "AMD Radeon GPU Profiler", List.of("RadeonGPUProfiler", "rgp"), Map.of(
                    "linux", List.of(HOME + "/RadeonDeveloperToolSuite*", "/opt/RadeonDeveloperToolSuite*"),
                    "windows", List.of(PF + "\\RadeonDeveloperToolSuite*", HOME + "\\RadeonDeveloperToolSuite*")),
                    List.of(), List.of("linux", "windows")),
            new Spec("rocprofv3", "AMD rocprofv3 (ROCm)", List.of("rocprofv3"), Map.of(
                    "linux", List.of("/opt/rocm/bin", "/opt/rocm-*/bin")), List.of("--version"), List.of("linux")),
            new Spec("uprof", "AMD uProf", List.of("AMDuProfCLI"), Map.of(
                    "linux", List.of("/opt/AMDuProf_*/bin", HOME + "/AMDuProf_*/bin"),
                    "windows", List.of(PF + "\\AMD\\AMDuProf\\bin")), List.of("--version"), List.of("linux", "windows")),
            new Spec("async-profiler", "async-profiler", List.of("asprof"), Map.of(
                    "linux", List.of("/opt/async-profiler*/bin", HOME + "/async-profiler*/bin", "/usr/local/async-profiler*/bin"),
                    "macos", List.of("/opt/async-profiler*/bin", HOME + "/async-profiler*/bin", "/opt/homebrew/bin")),
                    List.of("--version"), List.of("linux", "macos")),
            new Spec("perf", "Linux perf", List.of("perf"), Map.of(), List.of("--version"), List.of("linux")));

    /** Built-in data sources that only need TornadoVM / a JDK. */
    public static final Map<String, String> BUILTIN = Map.of(
            "tornado-profiler", "TornadoVM profiler (TornadoPulse)",
            "tornado-bytecodes", "TornadoVM bytecode log (TornadoViz)",
            "tornado-kernels", "TornadoVM generated kernels",
            "jfr", "JDK Flight Recorder",
            "jmh", "JMH results");

    public static Map<String, String> names() {
        Map<String, String> out = new LinkedHashMap<>(BUILTIN);
        SPECS.forEach(s -> out.put(s.id(), s.name()));
        return out;
    }

    /** Folders matching a pattern with '*' in its last part or parts, newest version (by name) first. */
    static List<Path> glob(String pattern) {
        if (!pattern.contains("*")) return List.of(Path.of(pattern));
        int star = pattern.indexOf('*');
        int sep = Math.max(pattern.lastIndexOf('/', star), pattern.lastIndexOf('\\', star));
        Path base = Path.of(sep < 0 ? "." : pattern.substring(0, sep));
        String rest = pattern.substring(sep + 1);
        String[] parts = rest.split("[/\\\\]", 2);
        List<Path> out = new ArrayList<>();
        if (!Files.isDirectory(base)) return out;
        PathMatcher m = FileSystems.getDefault().getPathMatcher("glob:" + parts[0]);
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(base)) {
            for (Path p : ds) {
                if (!m.matches(p.getFileName()) || !Files.isDirectory(p)) continue;
                if (parts.length == 1) out.add(p);
                else out.addAll(glob(p.toString() + java.io.File.separator + parts[1]));
            }
        } catch (IOException ignored) {
            Log.swallowed(ignored);
            // unreadable folder
        }
        out.sort(Comparator.comparing(Path::toString).reversed());
        return out;
    }

    static String version(String text) {
        Matcher m = Pattern.compile("(\\d+\\.\\d+(?:\\.\\d+){0,2})").matcher(text);
        return m.find() ? m.group(1) : "";
    }

    static Status detect(Spec spec, String os, String override) {
        Status s = new Status(spec.id(), spec.name(), false);
        if (!spec.osSupport().contains(os)) {
            s.notes.add(spec.name() + " does not run on " + os + ".");
            return s;
        }
        List<Path> dirs = new ArrayList<>();
        if (override != null && !override.isBlank()) {
            Path p = Path.of(override);
            if (Files.isRegularFile(p)) dirs.add(p.getParent());
            else dirs.addAll(List.of(p, p.resolve("bin"), p.resolve("bin64")));
        }
        for (String pattern : spec.searchDirs().getOrDefault(os, List.of())) dirs.addAll(glob(pattern));
        Optional<Path> path = Optional.empty();
        for (String exe : spec.executables()) {
            path = Command.which(exe, dirs, true);
            if (path.isPresent()) break;
        }
        if (path.isEmpty()) {
            Log.debug("%s: %s not found on the PATH%s", spec.id(), String.join(" or ", spec.executables()),
                    dirs.isEmpty() ? "" : " or in " + dirs);
            return s;
        }
        Log.debug("%s: found %s", spec.id(), path.get());
        s.installed = true;
        s.path = path.get().toString();
        if (!spec.versionArgs().isEmpty()) {
            List<String> cmd = new ArrayList<>(List.of(s.path));
            cmd.addAll(spec.versionArgs());
            s.version = version(Command.run(cmd, Duration.ofSeconds(30), null, null).output());
        } else {
            s.version = version(path.get().getParent().getFileName().toString());
        }
        if (spec.id().equals("async-profiler")) {
            Path lib = null;
            for (String n : List.of("libasyncProfiler.so", "libasyncProfiler.dylib")) {
                Path c = path.get().getParent().getParent().resolve("lib").resolve(n);
                if (Files.isRegularFile(c)) lib = c;
            }
            s.notes.add(lib != null ? "agent: " + lib : "libasyncProfiler not found next to asprof; JVM agent mode unavailable.");
        }
        if (spec.id().equals("perf") && os.equals("linux")) {
            try {
                int paranoid = Integer.parseInt(Files.readString(Path.of("/proc/sys/kernel/perf_event_paranoid")).strip());
                if (paranoid > 1) s.notes.add("kernel.perf_event_paranoid=" + paranoid
                        + ": sampling may need `sudo sysctl kernel.perf_event_paranoid=1`.");
            } catch (IOException | NumberFormatException ignored) {
                Log.swallowed(ignored);
                // not readable
            }
        }
        if (spec.id().equals("rgp")) {
            Optional<Path> panel = Command.which("RadeonDeveloperPanel", List.of(path.get().getParent()), false);
            s.notes.add(panel.map(p -> "Radeon Developer Panel: " + p)
                    .orElse("Radeon Developer Panel not found next to RGP; captures need the panel."));
        }
        return s;
    }

    public static Map<String, Status> detectAll(String os, Probes.JdkInfo jdk, boolean tornadoFound, Map<String, String> overrides) {
        Map<String, Status> out = new LinkedHashMap<>();
        for (Spec spec : SPECS) out.put(spec.id(), detect(spec, os, overrides == null ? null : overrides.get(spec.id())));
        for (String id : List.of("tornado-profiler", "tornado-bytecodes", "tornado-kernels")) {
            Status s = new Status(id, BUILTIN.get(id), tornadoFound);
            if (!tornadoFound) s.notes.add("Needs a TornadoVM installation.");
            out.put(id, s);
        }
        Status jmh = new Status("jmh", BUILTIN.get("jmh"), jdk.found());
        jmh.version = jdk.version();
        out.put("jmh", jmh);
        Status jfr = new Status("jfr", BUILTIN.get("jfr"), jdk.found() && jdk.supportsJfr());
        jfr.version = jdk.version();
        jfr.path = jdk.jfr();
        if (!jdk.found()) jfr.notes.add("No JDK found (set JAVA_HOME).");
        out.put("jfr", jfr);
        return out;
    }
}
