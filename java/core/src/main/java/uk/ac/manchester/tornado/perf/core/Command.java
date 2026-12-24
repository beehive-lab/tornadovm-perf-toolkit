// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** Running probe commands (never throws, always times out) and finding executables. */
public final class Command {
    public static final boolean IS_WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("win");
    public static final boolean IS_MAC = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");

    private Command() {}

    public record Result(boolean ok, int code, String stdout, String stderr) {
        public String output() { return stdout + (stderr.isEmpty() ? "" : "\n" + stderr); }
    }

    public static Result run(List<String> cmd) { return run(cmd, Duration.ofSeconds(20), null, null); }

    public static Result run(List<String> cmd, Duration timeout, Map<String, String> env, Path cwd) {
        long t0 = System.nanoTime();
        Result r = run0(cmd, timeout, env, cwd);
        if (Log.enabled()) {
            String err = r.stderr().strip();
            Log.debug("ran %s%s: exit %d in %.2f s%s", String.join(" ", cmd), cwd == null ? "" : " (in " + cwd + ")", r.code(),
                    (System.nanoTime() - t0) / 1e9, r.ok() || err.isEmpty() ? "" : "; stderr: " + err.lines().limit(3).reduce((a, b) -> a + " | " + b).orElse(""));
        }
        return r;
    }

    private static Result run0(List<String> cmd, Duration timeout, Map<String, String> env, Path cwd) {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (env != null) {
            pb.environment().clear();
            pb.environment().putAll(env);
        }
        if (cwd != null) pb.directory(cwd.toFile());
        Process p;
        try {
            p = pb.start();
        } catch (IOException | RuntimeException e) {
            return new Result(false, -1, "", String.valueOf(e.getMessage()));
        }
        try {
            p.getOutputStream().close();
        } catch (IOException ignored) {
            Log.swallowed(ignored);
            // nothing to send
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
        Thread a = pump(p.getInputStream(), out), b = pump(p.getErrorStream(), err);
        try {
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                a.join(2000);
                b.join(2000);
                return new Result(false, -1, out.toString(StandardCharsets.UTF_8),
                        "timed out after " + timeout.toSeconds() + " s");
            }
            a.join(5000);
            b.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
            return new Result(false, -1, "", "interrupted");
        }
        int code = p.exitValue();
        return new Result(code == 0, code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private static Thread pump(InputStream in, ByteArrayOutputStream sink) {
        Thread t = new Thread(() -> {
            try (in) {
                in.transferTo(sink);
            } catch (IOException ignored) {
                Log.swallowed(ignored);
                // process ended
            }
        }, "command-output");
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** An executable in {@code extraDirs}, then on PATH unless {@code searchPath} is false. */
    public static Optional<Path> which(String name, List<Path> extraDirs, boolean searchPath) {
        for (Path dir : extraDirs == null ? List.<Path>of() : extraDirs) {
            for (Path c : candidates(dir, name)) {
                if (Files.isRegularFile(c) && (IS_WINDOWS || Files.isExecutable(c))) return Optional.of(c);
            }
        }
        if (!searchPath) return Optional.empty();
        String path = System.getenv("PATH");
        if (path == null) return Optional.empty();
        List<Path> dirs = new ArrayList<>();
        for (String d : path.split(java.io.File.pathSeparator)) if (!d.isBlank()) dirs.add(Path.of(d));
        return which(name, dirs, false);
    }

    public static Optional<Path> which(String name) { return which(name, List.of(), true); }

    private static List<Path> candidates(Path dir, String name) { return candidates(dir, name, IS_WINDOWS); }

    /**
     * The files that may be {@code name} in a folder. Windows runs only files with an extension, and SDKs ship the scripts of
     * other systems next to them (TornadoVM's bin has {@code tornado} and {@code tornado.exe}, Maven's {@code mvn} and
     * {@code mvn.cmd}), so there the plain name is not an answer.
     */
    static List<Path> candidates(Path dir, String name, boolean windows) {
        if (!windows || name.contains(".")) return List.of(dir.resolve(name));
        return List.of(dir.resolve(name + ".exe"), dir.resolve(name + ".cmd"), dir.resolve(name + ".bat"));
    }

    public static String os() { return IS_WINDOWS ? "windows" : IS_MAC ? "macos" : "linux"; }
}
