// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Discovery of the JDK, TornadoVM (backends and devices) and the host hardware. */
public final class Probes {
    private Probes() {}

    // -- JDK -------------------------------------------------------------------------------------

    public record JdkInfo(boolean found, String java, String home, String version, int feature, String vendor,
                          String jfr, String jcmd) {
        public boolean supportsJfr() { return feature >= 11 || !jfr.isEmpty(); }

        public ObjectNode toJson() {
            ObjectNode o = Json.object();
            o.put("found", found).put("java", java).put("home", home).put("version", version).put("feature", feature)
                    .put("vendor", vendor).put("jfr", jfr).put("jcmd", jcmd).put("supports_jfr", supportsJfr());
            return o;
        }
    }

    static final Pattern JAVA_VERSION = Pattern.compile("version \"([^\"]+)\"");

    public static Object[] parseJavaVersion(String output) {
        Matcher m = JAVA_VERSION.matcher(output);
        String version = m.find() ? m.group(1) : "";
        int feature = 0;
        if (!version.isEmpty()) {
            String[] head = version.split("\\.");
            if (head[0].equals("1") && head.length > 1) feature = Integer.parseInt(head[1].replaceAll("\\D.*", ""));
            else {
                Matcher d = Pattern.compile("\\d+").matcher(head[0]);
                feature = d.find() ? Integer.parseInt(d.group()) : 0;
            }
        }
        String vendor = "";
        for (String line : output.split("\\R")) {
            if (line.contains("Runtime Environment")) {
                vendor = line.split("Runtime Environment")[0].strip();
                if (vendor.isEmpty()) vendor = line.strip();
                break;
            }
        }
        return new Object[]{version, feature, vendor};
    }

    /**
     * {@code home} if it is a JDK folder (with bin/java); the same JDK given as its macOS bundle (".jdk", with
     * Contents/Home inside) or with a "Contents/Home" it does not have; else "" (then the java on PATH).
     */
    public static String jdkHome(String home) {
        if (home == null || home.isBlank()) return "";
        Path path = Path.of(home);
        List<Path> candidates = new ArrayList<>(List.of(path, path.resolve("Contents").resolve("Home")));
        if (path.getFileName() != null && path.getFileName().toString().equals("Home") && path.getParent() != null
                && path.getParent().getFileName() != null && path.getParent().getFileName().toString().equals("Contents")
                && path.getParent().getParent() != null) {
            candidates.add(path.getParent().getParent());
        }
        for (Path c : candidates) {
            if (Files.exists(c.resolve("bin").resolve("java")) || Files.exists(c.resolve("bin").resolve("java.exe"))) return c.toString();
        }
        return "";
    }

    public static JdkInfo detectJdk(String javaHome) {
        String home = jdkHome(javaHome != null && !javaHome.isBlank() ? javaHome
                : Optional.ofNullable(System.getenv("JAVA_HOME")).orElse(""));
        Optional<Path> java = Command.which("java", home.isEmpty() ? List.of() : List.of(Path.of(home, "bin")), true);
        if (java.isEmpty()) return new JdkInfo(false, "", "", "", 0, "", "", "");
        if (home.isEmpty()) {
            try {
                Path real = java.get().toRealPath();
                home = real.getParent().getFileName().toString().equals("bin") ? real.getParent().getParent().toString() : "";
            } catch (IOException e) {
                home = "";
            }
        }
        Object[] v = parseJavaVersion(Command.run(List.of(java.get().toString(), "-version")).output());
        List<Path> bins = home.isEmpty() ? List.of() : List.of(Path.of(home, "bin"));
        String jfr = Command.which("jfr", bins, true).map(Path::toString).orElse("");
        String jcmd = Command.which("jcmd", bins, true).map(Path::toString).orElse("");
        return new JdkInfo(true, java.get().toString(), home, (String) v[0], (int) v[1], (String) v[2], jfr, jcmd);
    }

    // -- TornadoVM -------------------------------------------------------------------------------

    public static final class TornadoInstall {
        public boolean found;
        public String sdk = "", version = "", rawDevices = "";
        public List<String> launcher = new ArrayList<>(), backends = new ArrayList<>(), errors = new ArrayList<>();
        public List<Target> targets = new ArrayList<>();

        public ObjectNode toJson() {
            ObjectNode o = Json.object();
            o.put("found", found).put("sdk", sdk);
            o.set("launcher", Json.toArray(launcher));
            o.put("version", version);
            o.set("backends", Json.toArray(backends));
            ArrayNode t = o.putArray("targets");
            targets.forEach(x -> t.add(x.toJson()));
            o.set("errors", Json.toArray(errors));
            return o;
        }
    }

    /** (sdk folder, launcher command); empty when not found. */
    public static Map.Entry<String, List<String>> findLauncher(String sdk) {
        List<Path> roots = new ArrayList<>();
        for (String r : new String[]{sdk, System.getenv("TORNADO_SDK")}) if (r != null && !r.isBlank()) roots.add(Path.of(r));
        for (Path root : roots) {
            for (String name : List.of("tornado", "tornado.py")) {
                Optional<Path> p = Command.which(name, List.of(root.resolve("bin")), false);
                if (p.isPresent()) return Map.entry(root.toString(), commandFor(p.get()));
            }
        }
        Optional<Path> p = Command.which("tornado");
        if (p.isPresent()) {
            try {
                Path real = p.get().toRealPath();
                Path sdkDir = real.getParent().getFileName().toString().equals("bin") ? real.getParent().getParent() : real.getParent();
                return Map.entry(sdkDir.toString(), commandFor(p.get()));
            } catch (IOException e) {
                return Map.entry("", commandFor(p.get()));
            }
        }
        return Map.entry("", List.of());
    }

    private static List<String> commandFor(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".py")) {
            for (String py : Command.IS_WINDOWS ? List.of("python", "py", "python3") : List.of("python3", "python")) {
                Optional<Path> found = Command.which(py);
                // skip the Microsoft Store "App Execution Alias" stubs, which only open the Store
                if (found.isPresent() && !found.get().toString().toLowerCase(Locale.ROOT).contains("windowsapps")) {
                    return List.of(found.get().toString(), path.toString());
                }
            }
            return List.of(path.toString());
        }
        if (Command.IS_WINDOWS && (name.endsWith(".cmd") || name.endsWith(".bat"))) return List.of("cmd", "/c", path.toString());
        return List.of(path.toString());
    }

    /** The last 500 characters of a command's output, on one line. */
    static String tail(String text) {
        String one = String.join(" | ", text.strip().lines().map(String::strip).filter(x -> !x.isEmpty()).toList());
        return one.length() <= 500 ? one : "…" + one.substring(one.length() - 500);
    }

    /**
     * The environment for the tornado launcher: the SDK, and the JDK the toolkit uses (it reports that one), first on
     * PATH and as JAVA_HOME. Otherwise the launcher starts the shell's Java, which may be another version (e.g. a
     * project folder that switches to JDK 21 for a JDK 22+ TornadoVM). The SDK goes in TORNADO_SDK and TORNADOVM_HOME.
     */
    public static Map<String, String> launcherEnv(Map<String, String> base, String sdk, String javaHome) {
        Map<String, String> env = new HashMap<>(base);
        if (sdk != null && !sdk.isEmpty()) { // TORNADOVM_HOME too (the 8.x launcher reads it), replacing the shell's: with it pointing at
            env.put("TORNADO_SDK", sdk);       // another install, choosing a HIP SDK ran the CUDA one
            env.put("TORNADOVM_HOME", sdk);
        }
        if (javaHome != null && !javaHome.isEmpty() && Files.isDirectory(Path.of(javaHome, "bin"))) {
            env.put("JAVA_HOME", javaHome);
            String key = env.keySet().stream().filter(k -> k.equalsIgnoreCase("PATH")).findFirst().orElse("PATH");
            String path = env.getOrDefault(key, "");
            env.put(key, Path.of(javaHome, "bin") + (path.isEmpty() ? "" : java.io.File.pathSeparator + path));
        }
        return env;
    }

    public static TornadoInstall detectTornado(String sdk) {
        return detectTornado(sdk, "");
    }

    public static TornadoInstall detectTornado(String sdk, String javaHome) {
        TornadoInstall t = new TornadoInstall();
        Map.Entry<String, List<String>> found = findLauncher(sdk);
        if (found.getValue().isEmpty()) {
            t.errors.add("TornadoVM launcher not found: set TORNADO_SDK or add $TORNADO_SDK/bin to PATH, "
                    + "or choose the SDK folder in Settings.");
            return t;
        }
        t.found = true;
        t.sdk = found.getKey();
        t.launcher = new ArrayList<>(found.getValue());
        Map<String, String> env = launcherEnv(System.getenv(), t.sdk, javaHome);
        TreeSet<String> backends = new TreeSet<>();
        if (!t.sdk.isEmpty()) {
            Path file = Path.of(t.sdk, "etc", "tornado.backend");
            try {
                if (Files.isRegularFile(file)) backends.addAll(Devices.parseBackendFile(Files.readString(file, StandardCharsets.UTF_8)));
            } catch (IOException ignored) {
                Log.swallowed(ignored);
                // optional file
            }
        }
        Duration timeout = Duration.ofSeconds(60);
        List<String> cmd = new ArrayList<>(t.launcher);
        cmd.add("--version");
        String versionOutput = Devices.stripAnsi(Command.run(cmd, timeout, env, null).output());
        t.version = Devices.parseVersion(versionOutput);
        cmd = new ArrayList<>(t.launcher);
        cmd.add("--devices");
        Command.Result devices = Command.run(cmd, timeout, env, null);
        t.rawDevices = Devices.stripAnsi(devices.output());
        if (devices.ok() || devices.output().contains("Tornado device")) {
            t.targets = Devices.parseDevices(devices.output());
            if (t.targets.isEmpty()) {  // it ran, but printed no device: say what it printed instead
                String shown = tail(t.rawDevices);
                t.errors.add("`tornado --devices` listed no devices. It printed: " + (shown.isEmpty() ? "nothing" : shown));
            }
        } else {
            t.errors.add("`tornado --devices` failed: " + devices.output().strip().substring(0, Math.min(500, devices.output().strip().length())));
        }
        if (t.version.isEmpty()) {
            String shown = tail(versionOutput);
            t.errors.add("`tornado --version` printed no version. It printed: " + (shown.isEmpty() ? "nothing" : shown));
        }
        t.targets.forEach(x -> backends.add(x.backend));
        t.backends = new ArrayList<>(backends);
        return t;
    }

    // -- hardware ----------------------------------------------------------------------------------

    public record Gpu(String name, String vendor, String source) {}

    public record Hardware(String os, String osRelease, String arch, String cpuModel, String cpuVendor,
                           int coresLogical, Integer coresPhysical, List<Gpu> gpus) {
        public ObjectNode toJson() {
            ObjectNode o = Json.object();
            o.put("os", os).put("os_release", osRelease).put("arch", arch).put("cpu_model", cpuModel)
                    .put("cpu_vendor", cpuVendor).put("cores_logical", coresLogical);
            if (coresPhysical == null) o.putNull("cores_physical"); else o.put("cores_physical", coresPhysical);
            ArrayNode g = o.putArray("gpus");
            gpus.forEach(x -> g.addObject().put("name", x.name).put("vendor", x.vendor).put("source", x.source));
            Integer numa = numaNodes(os);
            if (numa == null) o.putNull("numa_nodes"); else o.put("numa_nodes", numa);
            return o;
        }
    }

    public static Hardware detectHardware() {
        String os = Command.os();
        String cpu = cpuModel(os);
        List<Gpu> gpus = new ArrayList<>();
        if (os.equals("linux") && Command.which("lspci").isPresent()) {
            for (String line : Command.run(List.of("lspci")).stdout().split("\\R")) {
                if (line.matches(".*(VGA compatible controller|3D controller|Display controller).*")) {
                    String[] parts = line.split(":", 3);
                    String name = parts[parts.length - 1].strip();
                    gpus.add(new Gpu(name, Devices.normalizeVendor(name), "lspci"));
                }
            }
        } else if (os.equals("windows")) {
            for (String n : Command.run(List.of("powershell", "-NoProfile", "-Command",
                    "Get-CimInstance Win32_VideoController | ForEach-Object { $_.Name }")).stdout().split("\\R")) {
                if (!n.isBlank()) gpus.add(new Gpu(n.strip(), Devices.normalizeVendor(n), "wmi"));
            }
        } else if (os.equals("macos")) {
            Matcher m = Pattern.compile("\"sppci_model\"\\s*:\\s*\"([^\"]+)\"").matcher(
                    Command.run(List.of("system_profiler", "-json", "SPDisplaysDataType"), Duration.ofSeconds(30), null, null).stdout());
            while (m.find()) gpus.add(new Gpu(m.group(1), Devices.normalizeVendor(m.group(1)), "system_profiler"));
        }
        if (Command.which("nvidia-smi").isPresent()) {
            Command.Result r = Command.run(List.of("nvidia-smi", "--query-gpu=name", "--format=csv,noheader"));
            if (r.ok()) {
                List<Gpu> smi = new ArrayList<>();
                for (String n : r.stdout().split("\\R")) if (!n.isBlank()) smi.add(new Gpu(n.strip(), "nvidia", "nvidia-smi"));
                if (!smi.isEmpty()) {  // the driver's names replace lspci/WMI's for NVIDIA cards, in place
                    int first = 0;
                    while (first < gpus.size() && !gpus.get(first).vendor().equals("nvidia")) first++;
                    List<Gpu> others = gpus.stream().filter(g -> !g.vendor().equals("nvidia")).toList();
                    List<Gpu> merged = new ArrayList<>(others.subList(0, Math.min(first, others.size())));
                    merged.addAll(smi);
                    merged.addAll(others.subList(Math.min(first, others.size()), others.size()));
                    gpus = merged;
                }
            }
        }
        return new Hardware(os, System.getProperty("os.version", ""), arch(os, System.getProperty("os.arch", "")), cpu,
                Devices.normalizeVendor(cpu), Runtime.getRuntime().availableProcessors(), physicalCores(os),
                new ArrayList<>(new LinkedHashSet<>(gpus)));
    }

    /** As Python's platform.machine().lower(): x86_64 on Linux and macOS, amd64 on Windows, arm64 on Apple silicon. */
    static String arch(String os, String javaArch) {
        String a = javaArch.toLowerCase(Locale.ROOT);
        if (a.equals("amd64") && !os.equals("windows")) return "x86_64";
        if (a.equals("aarch64") && !os.equals("linux")) return "arm64";
        return a;
    }

    /** Physical cores: distinct (physical id, core id) pairs in /proc/cpuinfo, sysctl on macOS, CIM on Windows. */
    static Integer physicalCores(String os) {
        try {
            if (os.equals("linux")) {
                java.util.Set<String> pairs = new java.util.HashSet<>();
                String phys = null, core = null;
                for (String line : Files.readAllLines(Path.of("/proc/cpuinfo"), java.nio.charset.StandardCharsets.ISO_8859_1)) {
                    if (line.startsWith("physical id")) phys = line.split(":", 2)[1].strip();
                    else if (line.startsWith("core id")) core = line.split(":", 2)[1].strip();
                    else if (line.isBlank() && core != null) {
                        pairs.add(phys + "/" + core);
                        phys = core = null;
                    }
                }
                if (core != null) pairs.add(phys + "/" + core);
                return pairs.isEmpty() ? null : pairs.size();
            }
            Command.Result r = os.equals("macos") ? Command.run(List.of("sysctl", "-n", "hw.physicalcpu"))
                    : os.equals("windows") ? Command.run(List.of("powershell", "-NoProfile", "-Command",
                            "(Get-CimInstance Win32_Processor | Measure-Object -Property NumberOfCores -Sum).Sum")) : null;
            if (r != null && r.ok() && r.stdout().strip().matches("\\d+")) return Integer.valueOf(r.stdout().strip());
        } catch (IOException | RuntimeException ignored) {
            Log.swallowed(ignored);
            // unknown
        }
        return null;
    }

    static Integer numaNodes(String os) {
        if (!os.equals("linux")) return null;
        try (var dirs = Files.newDirectoryStream(Path.of("/sys/devices/system/node"), "node[0-9]*")) {
            int n = 0;
            for (Path ignored : dirs) n++;
            return n == 0 ? null : n;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static String cpuModel(String os) {
        try {
            if (os.equals("linux")) {
                for (String line : Files.readAllLines(Path.of("/proc/cpuinfo"))) {
                    String low = line.toLowerCase(Locale.ROOT);
                    if (low.startsWith("model name") || low.startsWith("hardware") || low.startsWith("cpu model")) {
                        return line.split(":", 2)[1].strip();
                    }
                }
            } else if (os.equals("macos")) {
                Command.Result r = Command.run(List.of("sysctl", "-n", "machdep.cpu.brand_string"));
                if (r.ok() && !r.stdout().isBlank()) return r.stdout().strip();
            } else {
                Command.Result r = Command.run(List.of("powershell", "-NoProfile", "-Command",
                        "(Get-CimInstance Win32_Processor | Select-Object -First 1).Name"));
                if (r.ok() && !r.stdout().isBlank()) return r.stdout().strip();
            }
        } catch (IOException | RuntimeException ignored) {
            Log.swallowed(ignored);
            // fall back below
        }
        return System.getProperty("os.arch", "");
    }
}
