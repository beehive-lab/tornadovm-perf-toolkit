// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The state of NVIDIA GPUs around a measurement: performance state, SM clock, power,
 * temperature and the throttle counters, from {@code nvidia-smi -q}. Laptop GPUs in particular run at a fraction of their
 * clock on battery, in a quiet power mode, or hot; kernel times then change by tens of percent with nothing changed in the
 * program. A session records the state just before and after its launches, and samples the GPU while they run
 * ({@link Sampler}): how long a throttle reason was active while the GPU was busy. diff says so. The driver's throttle
 * counters are recorded too, but not used: on laptops they also count while the GPU is idle at a low clock (both SW
 * counters grew by 10 s in 10 s idle on an RTX 5080 Laptop GPU), so they say nothing about the measured kernels.
 */
public final class GpuState {
    private GpuState() {}

    /** Throttle ("clocks event") reasons whose counters say the GPU was held back. */
    static final Map<String, String> THROTTLE_COUNTERS = Map.of("SW Power Capping", "sw_power_cap", "SW Thermal Slowdown", "sw_thermal",
            "HW Thermal Slowdown", "hw_thermal", "HW Power Braking", "hw_power_brake");
    public static final Map<String, String> THROTTLE_NAMES = Map.of("sw_power_cap", "power cap", "sw_thermal", "thermal slowdown",
            "hw_thermal", "hardware thermal slowdown", "hw_power_brake", "power brake");
    /** Seconds of a throttle reason in a run that diff mentions. */
    public static final double THROTTLED_S = 0.5;
    /** Sampler: one sample every this many milliseconds. */
    static final int SAMPLE_MS = 500;
    /** A sample with at least this GPU utilisation counts as busy. */
    static final double BUSY_PERCENT = 30;
    /** The sampler's reasons as query fields: {reason, field}. */
    static final String[][] REASON_FIELDS = {{"sw_power_cap", "sw_power_cap"}, {"sw_thermal", "sw_thermal_slowdown"},
            {"hw_thermal", "hw_thermal_slowdown"}, {"hw_power_brake", "hw_power_brake_slowdown"}};
    static final Pattern LINE = Pattern.compile("^(\\s*)(.+?)\\s*:\\s*(.*?)\\s*$");
    static final Pattern GPU = Pattern.compile("^GPU [0-9A-Fa-f]+:[0-9A-Fa-f:.]+\\s*$");
    static final Pattern NUMBER = Pattern.compile("^(-?\\d+(?:\\.\\d+)?)");

    /** One entry per GPU of {@code nvidia-smi -q -d PERFORMANCE,CLOCK,POWER,TEMPERATURE} (older drivers' names too). */
    public static ArrayNode parse(String text) {
        ArrayNode gpus = Json.array();
        ObjectNode gpu = null;
        String section = "";
        for (String raw : text.split("\\R")) {
            if (GPU.matcher(raw).matches()) {
                gpu = gpus.addObject();
                gpu.put("bus_id", raw.substring(4).strip());
                gpu.putObject("throttle_counters_s");
                section = "";
                continue;
            }
            if (gpu == null || raw.isBlank()) continue;
            Matcher m = LINE.matcher(raw);
            if (!m.matches()) { // a section header
                if (raw.length() - raw.stripLeading().length() <= 4) section = raw.strip();
                continue;
            }
            String key = m.group(2), value = m.group(3);
            Matcher n = NUMBER.matcher(value);
            Double num = n.find() ? Double.valueOf(n.group(1)) : null;
            if (key.equals("Product Name")) gpu.put("name", value);
            else if (key.equals("Performance State")) gpu.put("pstate", value);
            else if (key.equals("SM") && section.equals("Clocks") && num != null) gpu.put("sm_clock_mhz", num);
            else if (key.equals("SM") && section.equals("Max Clocks") && num != null) gpu.put("sm_clock_max_mhz", num);
            else if ((key.equals("Instantaneous Power Draw") || key.equals("Power Draw")) && num != null && !gpu.has("power_w")) gpu.put("power_w", num);
            else if ((key.equals("Current Power Limit") || key.equals("Power Limit") || key.equals("Enforced Power Limit")) && num != null
                    && !gpu.has("power_limit_w")) gpu.put("power_limit_w", num);
            else if (key.equals("GPU Current Temp") && num != null) gpu.put("temperature_c", num);
            else if (section.startsWith("Clocks") && section.contains("Counters") && THROTTLE_COUNTERS.containsKey(key) && num != null) {
                ((ObjectNode) gpu.get("throttle_counters_s")).put(THROTTLE_COUNTERS.get(key), Math.round(num / 1e6 * 1000) / 1000.0);
            } else if ((section.equals("Clocks Event Reasons") || section.equals("Clocks Throttle Reasons")) && value.equals("Active")
                    && !key.equals("Idle")) {
                (gpu.has("active_reasons") ? (ArrayNode) gpu.get("active_reasons") : gpu.putArray("active_reasons")).add(key);
            }
        }
        return gpus;
    }

    /** nvidia-smi: the system property tornado.perf.nvidiaSmi (tests: a stand-in, or "none"), else the one on PATH. */
    static Optional<Path> smi() {
        String given = System.getProperty("tornado.perf.nvidiaSmi");
        if (given != null) return given.isBlank() || given.equals("none") ? Optional.empty() : Optional.of(Path.of(given));
        return Command.which("nvidia-smi");
    }

    /** The NVIDIA GPUs' state now, or null without nvidia-smi. */
    public static ArrayNode nvidiaState() {
        Optional<Path> smi = smi();
        if (smi.isEmpty()) return null;
        Command.Result r = Command.run(List.of(smi.get().toString(), "-q", "-d", "PERFORMANCE,CLOCK,POWER,TEMPERATURE"), Duration.ofSeconds(10), null, null);
        return r.ok() ? parse(r.output()) : null;
    }

    /** Seconds each throttle reason was active between two states ({reason: s}, positive only), summed over the GPUs seen both times. */
    public static ObjectNode throttled(JsonNode before, JsonNode after) {
        TreeMap<String, Double> out = new TreeMap<>();
        for (JsonNode b : before) {
            JsonNode a = null;
            for (JsonNode x : after) if (x.path("bus_id").asText().equals(b.path("bus_id").asText())) a = x;
            if (a == null) continue;
            var it = a.path("throttle_counters_s").fields();
            while (it.hasNext()) {
                var f = it.next();
                double delta = f.getValue().asDouble() - b.path("throttle_counters_s").path(f.getKey()).asDouble(f.getValue().asDouble());
                if (delta > 0) out.merge(f.getKey(), delta, Double::sum);
            }
        }
        ObjectNode o = Json.object();
        out.forEach((k, v) -> o.put(k, Math.round(v * 1000) / 1000.0));
        return o;
    }

    public static boolean isNvidia(JsonNode target) {
        String backend = target == null ? "" : target.path("backend").asText("");
        return backend.equals("ptx") || backend.equals("cuda") || (target != null && target.path("vendor").asText("").equals("nvidia"));
    }

    static String sampleQuery(String prefix) {
        List<String> f = new ArrayList<>(List.of("pci.bus_id", "utilization.gpu", "clocks.sm", "clocks.max.sm"));
        for (String[] r : REASON_FIELDS) f.add(prefix + "." + r[1]);
        return String.join(",", f);
    }

    /** One line of the sampler's CSV query, or null for a line that is not a sample (an error, N/A). */
    static ObjectNode parseSample(String line) {
        String[] parts = line.split(",", -1);
        if (parts.length != 4 + REASON_FIELDS.length) return null;
        ObjectNode s = Json.object();
        try {
            s.put("bus_id", parts[0].strip()).put("utilization", Double.parseDouble(parts[1].strip()))
                    .put("sm_clock_mhz", Double.parseDouble(parts[2].strip())).put("sm_clock_max_mhz", Double.parseDouble(parts[3].strip()));
        } catch (NumberFormatException e) {
            return null;
        }
        ArrayNode held = s.putArray("held");
        for (int i = 0; i < REASON_FIELDS.length; i++) if (parts[4 + i].strip().equalsIgnoreCase("active")) held.add(REASON_FIELDS[i][0]);
        return s;
    }

    /** What the samples say about the busy GPU: busy time, its median SM clock against the maximum, and how long each throttle
     *  reason was active while busy. */
    static ObjectNode summarizeSamples(List<ObjectNode> samples, double intervalS) {
        List<ObjectNode> busy = samples.stream().filter(s -> s.path("utilization").asDouble() >= BUSY_PERCENT).toList();
        TreeMap<String, Double> held = new TreeMap<>();
        for (ObjectNode s : busy) for (JsonNode r : s.path("held")) held.merge(r.asText(), intervalS, Double::sum);
        ObjectNode out = Json.object();
        out.put("interval_s", intervalS).put("samples", samples.size()).put("busy_s", Math.round(busy.size() * intervalS * 1000) / 1000.0);
        ObjectNode h = out.putObject("held_back_s");
        held.forEach((k, v) -> h.put(k, Math.round(v * 1000) / 1000.0));
        if (!busy.isEmpty()) {
            List<Double> clocks = new ArrayList<>(busy.stream().map(s -> s.path("sm_clock_mhz").asDouble()).toList());
            Collections.sort(clocks);
            out.put("busy_sm_clock_mhz", clocks.get(clocks.size() / 2));
            out.put("sm_clock_max_mhz", busy.stream().mapToDouble(s -> s.path("sm_clock_max_mhz").asDouble()).max().orElse(0));
        }
        return out;
    }

    /** Samples the NVIDIA GPUs while a measurement runs: one {@code nvidia-smi --query-gpu ... --loop-ms} process (NVML stays open, so a
     *  sample costs little), read on a thread, stopped by {@link #stop()}. */
    public static final class Sampler {
        final String smi;
        final int intervalMs;
        final List<ObjectNode> samples = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch first = new CountDownLatch(1);
        volatile boolean stopped;
        volatile Process proc;
        final Thread thread;

        Sampler(String smi, int intervalMs) {
            this.smi = smi;
            this.intervalMs = intervalMs;
            this.thread = new Thread(this::read, "gpu-sampler");
            this.thread.setDaemon(true);
        }

        private void read() {
            try {
                for (String prefix : List.of("clocks_event_reasons", "clocks_throttle_reasons")) { // older drivers: the second
                    if (stopped) return;
                    try {
                        proc = new ProcessBuilder(smi, "--query-gpu=" + sampleQuery(prefix), "--format=csv,noheader,nounits", "--loop-ms=" + intervalMs)
                                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                    } catch (IOException e) {
                        return;
                    }
                    try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                        for (String line; (line = r.readLine()) != null; ) {
                            ObjectNode s = parseSample(line);
                            if (s != null) {
                                samples.add(s);
                                first.countDown();
                            }
                        }
                    } catch (IOException e) {
                        // stopped
                    }
                    if (!samples.isEmpty()) return;
                }
            } finally {
                first.countDown(); // no samples from either query
            }
        }

        public ObjectNode stop() {
            try {
                first.await(2, TimeUnit.SECONDS); // a launch shorter than nvidia-smi's start-up still gets its sample
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            stopped = true;
            Process p = proc;
            if (p != null && p.isAlive()) {
                p.descendants().forEach(ProcessHandle::destroy);
                p.destroy();
                try {
                    if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            try {
                thread.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            synchronized (samples) {
                return summarizeSamples(new ArrayList<>(samples), intervalMs / 1000.0);
            }
        }
    }

    /** A running sampler, or null without nvidia-smi. */
    public static Sampler startSampler() {
        Optional<Path> smi = smi();
        if (smi.isEmpty()) return null;
        Sampler s = new Sampler(smi.get().toString(), SAMPLE_MS);
        s.thread.start();
        return s;
    }

    /** Busy SM clocks this far apart (fraction) are different states. */
    static final double CLOCK_DIFFERS = 0.05;

    /** A session's GPU state while it worked (environment.gpu): the throttle reasons held for THROTTLED_S or more ({@code held}),
     *  the busy time and median SM clock while busy against the maximum, and the power limit. Null without GPU data. */
    public static ObjectNode condition(JsonNode environment) {
        JsonNode gpu = environment == null ? Json.object() : environment.path("gpu");
        if (!gpu.path("before").isArray() || gpu.path("before").isEmpty()) return null;
        ObjectNode out = Json.object();
        ObjectNode held = out.putObject("held");
        gpu.path("throttled_s").fields().forEachRemaining(f -> { if (f.getValue().asDouble() >= THROTTLED_S) held.set(f.getKey(), f.getValue()); });
        JsonNode sampled = gpu.path("sampled");
        for (String k : List.of("busy_s", "busy_sm_clock_mhz", "sm_clock_max_mhz")) {
            if (sampled.has(k) && !sampled.get(k).isNull()) out.set(k, sampled.get(k));
        }
        JsonNode limit = gpu.path("before").get(0).path("power_limit_w");
        if (limit.isNumber()) out.set("power_limit_w", limit);
        return out;
    }

    /** {@code power cap 3.0 s, 1995 of 3090 MHz while busy, 80 W limit} (the parts that are known). */
    public static String describe(JsonNode cond) {
        List<String> parts = new ArrayList<>();
        TreeMap<String, Double> held = new TreeMap<>();
        cond.path("held").fields().forEachRemaining(f -> held.put(f.getKey(), f.getValue().asDouble()));
        held.forEach((k, v) -> parts.add(THROTTLE_NAMES.getOrDefault(k, k) + " " + PyFormat.fixed(v, 1) + " s"));
        if (parts.isEmpty()) parts.add("not held back");
        if (cond.path("busy_sm_clock_mhz").isNumber()) {
            parts.add(PyFormat.fixed(cond.get("busy_sm_clock_mhz").asDouble(), 0) + " of " + PyFormat.fixed(cond.path("sm_clock_max_mhz").asDouble(0), 0)
                    + " MHz while busy");
        }
        if (cond.path("power_limit_w").isNumber()) parts.add(PyFormat.fixed(cond.get("power_limit_w").asDouble(), 0) + " W limit");
        return String.join(", ", parts);
    }

    /** Whether two runs worked in different GPU states: different throttle reasons, busy clocks more than CLOCK_DIFFERS apart, or
     *  different power limits while the power cap held a run back. A laptop GPU at its power limit in both runs is the same state;
     *  so are runs whose limit moved without capping them: laptops move it all the time (NVIDIA Dynamic Boost: 86 to 110 W
     *  between runs on the rog's RTX 5080), and a limit the GPU never reached did not change how it worked. */
    public static boolean statesDiffer(JsonNode a, JsonNode b) {
        java.util.Set<String> ha = new java.util.TreeSet<>(), hb = new java.util.TreeSet<>();
        a.path("held").fieldNames().forEachRemaining(ha::add);
        b.path("held").fieldNames().forEachRemaining(hb::add);
        if (!ha.equals(hb)) return true;
        double ca = a.path("busy_sm_clock_mhz").asDouble(0), cb = b.path("busy_sm_clock_mhz").asDouble(0);
        if (ca > 0 && cb > 0 && Math.abs(ca - cb) / Math.max(ca, cb) > CLOCK_DIFFERS) return true;
        boolean capped = ha.contains("sw_power_cap");  // the same held reasons in both runs here
        return capped && a.path("power_limit_w").isNumber() && b.path("power_limit_w").isNumber()
                && Math.abs(a.get("power_limit_w").asDouble() - b.get("power_limit_w").asDouble()) >= 1;
    }
}
