// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Starting Java programs: TornadoVM's flags for plain java, and .java files compiled for the Java that runs them. */
public final class Launch {
    private Launch() {}

    /** The tornado launcher's options as JVM system properties (for java + TornadoVM's flags). */
    public static List<String> flagsToProperties(List<String> flags) {
        List<String> props = new ArrayList<>();
        for (int i = 0; i < flags.size(); i++) {
            String f = flags.get(i);
            boolean withValue = f.equals("--enableProfiler") || f.equals("--dumpProfiler");
            String value = withValue && i + 1 < flags.size() ? flags.get(i + 1) : "";
            switch (f) {
                case "--printBytecodes" -> props.add("-Dtornado.print.bytecodes=True");
                case "--printKernel" -> props.add("-Dtornado.printKernel=True");
                case "--enableProfiler" -> {  // silent: collect internally; console: print JSON to stdout
                    props.add("-Dtornado.profiler=True");
                    if (!value.equals("console")) props.add("-Dtornado.log.profiler=True");
                }
                case "--dumpProfiler" -> props.addAll(List.of("-Dtornado.profiler=True", "-Dtornado.log.profiler=True",
                        "-Dtornado.profiler.dump.dir=" + value));
                default -> throw new IllegalArgumentException("Cannot pass the TornadoVM launcher option " + f + " to plain java.");
            }
            if (withValue) i++;
        }
        return props;
    }

    private static final Map<String, List<String>> PRINTED = new ConcurrentHashMap<>();

    /**
     * The java command line `tornado --printJavaFlags` prints (java first, when it prints one), asked with the JDK the toolkit
     * reports ({@code javaHome}; else the shell's JAVA_HOME), as every launch is: the launcher starts $JAVA_HOME/bin/java.
     */
    static List<String> printedCommand(List<String> launcher, String sdk, String jdkHome) {
        String javaHome = jdkHome != null && !jdkHome.isEmpty() ? jdkHome : Optional.ofNullable(System.getenv("JAVA_HOME")).orElse("");
        return PRINTED.computeIfAbsent(launcher + "|" + sdk + "|" + javaHome, k -> {
            Map<String, String> env = Probes.launcherEnv(System.getenv(), sdk, javaHome);
            List<String> cmd = new ArrayList<>(launcher);
            cmd.add("--printJavaFlags");
            String out = Devices.stripAnsi(Command.run(cmd, Duration.ofSeconds(60), env, null).output());
            String line = "";
            for (String l : out.split("\\R")) if (!l.isBlank() && (l.contains(" -") || l.strip().startsWith("-"))) line = l.strip();
            return Shell.split(line);
        });
    }

    static boolean isJava(String token) {
        String n = Path.of(token).getFileName().toString().toLowerCase();
        return n.equals("java") || n.equals("java.exe");
    }

    public static List<String> javaFlags(List<String> launcher, String sdk) {
        return javaFlags(launcher, sdk, "");
    }

    /** TornadoVM's JVM flags; {@code javaHome}: the JDK the toolkit reports (else the shell's JAVA_HOME). */
    public static List<String> javaFlags(List<String> launcher, String sdk, String javaHome) {
        if (launcher == null || launcher.isEmpty()) throw new IllegalArgumentException("TornadoVM launcher not found (needed to read TornadoVM's JVM flags).");
        List<String> tokens = new ArrayList<>(printedCommand(launcher, sdk, javaHome));
        if (!tokens.isEmpty() && isJava(tokens.get(0))) tokens.remove(0);
        if (tokens.isEmpty()) throw new IllegalArgumentException("`tornado --printJavaFlags` printed no JVM flags; use the tornado launcher instead.");
        return tokens;
    }

    /** java <TornadoVM flags> <options> -cp CP Main args, or a JMH benchmark run. */
    public static List<String> buildJavaCommand(RunConfig c, String java, List<String> tornadoJavaFlags, List<String> jvm,
                                                List<String> flags, List<String> args, String jmhResult) {
        if (java == null || java.isEmpty()) throw new IllegalArgumentException("No JDK found (java); set JAVA_HOME or choose the JDK in Settings.");
        List<String> tornadoJvm = new ArrayList<>(tornadoJavaFlags);
        tornadoJvm.addAll(flagsToProperties(flags));
        tornadoJvm.addAll(jvm);
        List<String> cmd = new ArrayList<>(List.of(java));
        if (c.mode.equals("jmh")) {  // the JMH harness forks benchmark JVMs: TornadoVM's flags go to the forks
            cmd.addAll(List.of("-jar", c.jar));
            cmd.addAll(c.jmhArgs);
            cmd.addAll(List.of("-rf", "json", "-rff", jmhResult, "-jvmArgsAppend", String.join(" ", tornadoJvm)));
            return cmd;
        }
        cmd.addAll(tornadoJvm);
        switch (c.mode) {
            case "jar" -> cmd.addAll(List.of("-jar", c.jar));
            case "module" -> cmd.addAll(List.of("-m", c.module));
            default -> {
                if (!c.classpath.isEmpty()) cmd.addAll(List.of("-cp", c.classpath));
                cmd.add(c.mainClass);
            }
        }
        cmd.addAll(args);
        return cmd;
    }

    // -- JDK tools and versions --------------------------------------------------------------------

    public static String jdkTool(Environment env, String name) {
        String home = env == null ? "" : env.jdk.home();
        List<Path> dirs = home.isEmpty() ? List.of() : List.of(Path.of(home, "bin"));
        return Command.which(name, dirs, true).map(Path::toString).orElse("");
    }

    private static final Pattern VERSION = Pattern.compile("(?:version\\s+\"|javac\\s+)(\\d+)(?:\\.(\\d+))?");
    private static final Map<String, Integer> MAJORS = new ConcurrentHashMap<>();

    /** Feature version of a java/javac executable (e.g. 25); 0 when unknown. */
    public static int javaMajor(String exe) {
        if (exe == null || exe.isEmpty() || !Files.exists(Path.of(exe))) return 0;
        return MAJORS.computeIfAbsent(exe, k -> {
            Matcher m = VERSION.matcher(Command.run(List.of(k, "-version"), Duration.ofSeconds(60), null, null).output());
            if (!m.find()) return 0;
            int major = Integer.parseInt(m.group(1));
            return major == 1 && m.group(2) != null ? Integer.parseInt(m.group(2)) : major;  // "1.8.0" -> 8
        });
    }

    public static final int MIN_TORNADO_JAVA = 21;

    /** The java that will run the program: the toolkit's JDK for plain java and java + TornadoVM's flags,
     *  the one the tornado launcher starts otherwise ($JAVA_HOME/bin/java, then PATH, when it prints a bare java). */
    public static String runtimeJava(RunConfig c, Environment env) {
        if (c.launcher.equals("plain") || c.launcher.equals("java") || env == null || env.tornado.launcher.isEmpty()) {
            return env == null ? "" : env.jdk.java();
        }
        // the JDK the toolkit reports: every launch gets it as JAVA_HOME (Probes.launcherEnv)
        String home = env.jdk.home().isEmpty() ? Optional.ofNullable(System.getenv("JAVA_HOME")).orElse("") : env.jdk.home();
        List<String> tokens = printedCommand(env.tornado.launcher, env.tornado.sdk, home);
        String printed = !tokens.isEmpty() && isJava(tokens.get(0)) ? tokens.get(0) : "";
        List<String> candidates = new ArrayList<>();
        if (!printed.isEmpty() && Path.of(printed).isAbsolute()) candidates.add(printed);
        if (!home.isEmpty()) {
            candidates.add(Path.of(home, "bin", "java").toString());
            candidates.add(Path.of(home, "bin", "java.exe").toString());
        }
        Command.which(printed.isEmpty() ? "java" : printed).ifPresent(p -> candidates.add(p.toString()));
        return candidates.stream().filter(p -> Files.isRegularFile(Path.of(p))).findFirst().orElse("");
    }

    // -- a .java or .class file ----------------------------------------------------------------------

    private static final Pattern PACKAGE = Pattern.compile("^\\s*package\\s+([\\w.]+)\\s*;", Pattern.MULTILINE);

    /**
     * Mode file: compile a .java (with the other .java files of its folder) into a cache folder for
     * the Java that will run it, or locate a .class file. Returns the config to launch: classpath +
     * main class. Recompiled only when a source, the classpath or a JDK changed.
     */
    public static RunConfig prepareJavaFile(RunConfig config, Environment env) throws IOException {
        if (!config.mode.equals("file")) return config;
        if (config.javaFile.isEmpty()) throw new IllegalArgumentException("Choose the .java or .class file to run.");
        Path src = Path.of(expand(config.javaFile));
        if (!src.isAbsolute() && !config.workingDir.isEmpty()) src = Path.of(expand(config.workingDir)).resolve(src);
        if (!Files.isRegularFile(src)) throw new IllegalArgumentException(src + " does not exist.");
        src = src.toAbsolutePath().normalize();  // a bare "MatMul.java" has no parent folder to look in
        List<String> extra = new ArrayList<>();
        for (String e : config.classpath.split(java.io.File.pathSeparator)) if (!e.isBlank()) extra.add(e);
        String fileName = src.getFileName().toString();
        RunConfig out = config.copy();
        if (fileName.endsWith(".class")) {
            String main = classNameOf(src, env);
            int depth = (int) main.chars().filter(ch -> ch == '.').count();
            Path root = src.getParent();
            for (int i = 0; i < depth; i++) root = root.getParent();
            out.mode = "classpath";
            out.mainClass = main;
            List<String> cp = new ArrayList<>(List.of(root.toString()));
            cp.addAll(extra);
            out.classpath = String.join(java.io.File.pathSeparator, cp);
            return out;
        }
        if (!fileName.endsWith(".java")) throw new IllegalArgumentException(fileName + ": choose a .java or .class file.");
        String text = Files.readString(src, StandardCharsets.UTF_8);
        Matcher pm = PACKAGE.matcher(text);
        String stem = fileName.substring(0, fileName.length() - 5);
        String main = pm.find() ? pm.group(1) + "." + stem : stem;
        List<Path> sources;
        try (Stream<Path> s = Files.list(src.getParent())) {
            sources = s.filter(p -> p.toString().endsWith(".java")).sorted().toList();  // helper classes of the same package
        }
        boolean usesTornado = false;
        for (Path p : sources) if (Files.readString(p, StandardCharsets.UTF_8).contains("uk.ac.manchester.tornado")) usesTornado = true;
        if (usesTornado && config.launcher.equals("plain")) {
            throw new IllegalArgumentException(fileName + " uses TornadoVM (it imports uk.ac.manchester.tornado.api). Java profiling "
                    + "runs plain Java without TornadoVM: profile it in 2 · TornadoVM profiling, or choose the plain-Java version of the code here.");
        }
        List<String> compileCp = new ArrayList<>(extra);
        if (!config.launcher.equals("plain")) {
            Optional<Path> api = Optional.empty();
            if (env != null && !env.tornado.sdk.isEmpty()) {
                try (Stream<Path> w = Files.walk(Path.of(env.tornado.sdk))) {
                    api = w.filter(p -> p.getFileName().toString().matches("tornado-api.*\\.jar")).sorted().findFirst();
                }
            }
            if (usesTornado && api.isEmpty()) {
                throw new IllegalArgumentException(fileName + " uses TornadoVM, but no TornadoVM SDK (with tornado-api*.jar) was found "
                        + "to compile it: set the TornadoVM SDK in Settings.");
            }
            api.ifPresent(p -> compileCp.add(p.toString()));
        }
        String javac = jdkTool(env, "javac");
        if (javac.isEmpty()) throw new IllegalArgumentException("javac (part of the JDK) was not found: set the JDK in Settings.");
        int compiler = javaMajor(javac);
        // The Java that runs the classes: TornadoVM's (tornado launcher) or the JDK's (java + TornadoVM's flags,
        // used when a path has a space): compile for the older one, which both can load.
        TreeSet<Integer> runtimes = new TreeSet<>(List.of(javaMajor(runtimeJava(config, env))));
        if (!config.launcher.equals("plain") && env != null) runtimes.add(javaMajor(env.jdk.java()));
        runtimes.remove(0);
        int runtime = runtimes.isEmpty() ? 0 : runtimes.first();
        List<String> release = new ArrayList<>();
        if (runtime > 0 && compiler > 0 && runtime < compiler) release = List.of("--release", String.valueOf(runtime));
        else if (compiler > 0 && runtime == 0 && !config.launcher.equals("plain")) {
            release = List.of("--release", String.valueOf(Math.min(compiler, MIN_TORNADO_JAVA)));
        }
        Path build = AppDirs.cache().resolve("classes").resolve(sha1(src.toAbsolutePath().normalize().toString()).substring(0, 12));
        Path stamp = build.resolve(".compiled");
        String key = String.join("\n", String.join(java.io.File.pathSeparator, compileCp), javac, String.valueOf(compiler),
                String.valueOf(runtime), String.join(" ", release), "-g");
        long newest = 0;
        for (Path p : sources) newest = Math.max(newest, Files.getLastModifiedTime(p).toMillis());
        boolean fresh = Files.isRegularFile(stamp) && Files.getLastModifiedTime(stamp).toMillis() >= newest
                && Files.readString(stamp).equals(key);
        if (!fresh) {
            Files.createDirectories(build);
            List<String> cmd = new ArrayList<>(List.of(javac));
            cmd.addAll(release);
            cmd.addAll(List.of("-g", "-d", build.toString()));  // -g: older TornadoVM (5.2.0) runs a kernel without local variable names on the CPU
            if (!compileCp.isEmpty()) cmd.addAll(List.of("-cp", String.join(java.io.File.pathSeparator, compileCp)));
            sources.forEach(p -> cmd.add(p.toString()));
            Command.Result r = Command.run(cmd, Duration.ofMinutes(10), null, null);
            if (!r.ok() && r.output().contains("preview features") && (runtime > 0 || compiler > 0)) {
                // TornadoVM built for JDK 21 uses Java 21 preview features (FFM): compile with them too
                List<String> retry = new ArrayList<>(List.of(javac, "--enable-preview", "--release", String.valueOf(runtime > 0 ? runtime : compiler)));
                retry.addAll(cmd.subList(1 + release.size(), cmd.size()));
                r = Command.run(retry, Duration.ofMinutes(10), null, null);
            }
            if (!r.ok()) {
                StringBuilder errors = new StringBuilder();
                for (String l : r.output().split("\\R")) if (!l.startsWith("Picked up ")) errors.append(l).append('\n');
                String e = errors.toString().strip();
                throw new IllegalArgumentException("Compiling " + fileName + " failed: " + e.substring(Math.max(0, e.length() - 1200)));
            }
            Files.writeString(stamp, key);
        }
        out.mode = "classpath";
        out.mainClass = main;
        List<String> cp = new ArrayList<>(List.of(build.toString()));
        cp.addAll(extra);
        out.classpath = String.join(java.io.File.pathSeparator, cp);
        return out;
    }

    static String classNameOf(Path classFile, Environment env) {
        String javap = jdkTool(env, "javap");
        if (javap.isEmpty()) throw new IllegalArgumentException("javap (part of the JDK) was not found: set the JDK in Settings.");
        String out = Command.run(List.of(javap, classFile.toString())).output();
        Matcher m = Pattern.compile("(?:class|interface|enum|record)\\s+([\\w.$]+)").matcher(out);
        if (!m.find()) throw new IllegalArgumentException("Could not read the class name of " + classFile.getFileName() + ".");
        return m.group(1);
    }

    static String expand(String p) { return p.startsWith("~") ? System.getProperty("user.home") + p.substring(1) : p; }

    static String sha1(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Before launching -cp CP Main with plain java: is Main on the classpath? */
    public static List<String> checkMainClass(RunConfig c) {
        if (!c.mode.equals("classpath") || c.mainClass.isEmpty() || c.classpath.isEmpty() || !c.launcher.equals("plain")) return List.of();
        String rel = c.mainClass.replace('.', '/') + ".class";
        Path base = c.workingDir.isEmpty() ? Path.of("").toAbsolutePath() : Path.of(expand(c.workingDir));
        LinkedHashSet<String> looked = new LinkedHashSet<>();
        for (String entry : c.classpath.split(java.io.File.pathSeparator)) {
            if (entry.isBlank()) continue;
            Path p = Path.of(expand(entry.strip()));
            if (!p.isAbsolute()) p = base.resolve(p);
            if (Files.isDirectory(p)) {
                if (Files.isRegularFile(p.resolve(rel))) return List.of();
                looked.add(p + " (folder)");
            } else if (Files.isRegularFile(p) && p.toString().toLowerCase().matches(".*\\.(jar|zip)")) {
                try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(p.toFile())) {
                    if (z.getEntry(rel) != null) return List.of();
                } catch (IOException ignored) {
                    Log.swallowed(ignored);
                    // not a readable archive
                }
                looked.add(p + " (JAR)");
            } else if (p.getFileName() != null && p.getFileName().toString().equals("*")) {
                return List.of();  // a wildcard: java expands it
            } else {
                looked.add(p + " (does not exist)");
            }
        }
        return List.of(c.mainClass + " is not on the classpath: no " + rel + " in " + String.join("; ", looked)
                + ". The classpath must name the folder that contains the top package folder (e.g. target/classes) or a JAR "
                + "with the class; compile first, or choose the .java file itself (Java file…).");
    }
}
