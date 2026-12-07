// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.toml.TomlMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * What an agent may run through the agent API (a port of agent/policy.py). The agent chooses what to measure, not
 * what to execute: registered projects, sessions recorded on this machine, Java programs from the folder the server
 * was started in (or the --allow-root folders), app recipes, and remote hosts the person allowed. Every launch has a
 * time limit and a profile has a launch budget.
 */
public final class AgentPolicy {
    /** JVM options that load or run other code (agents, native libraries, commands on error, argument files). */
    static final List<String> DENIED_JVM_PREFIXES = List.of("-javaagent", "-agentpath", "-agentlib", "-xrun", "-xx:onerror",
            "-xx:onoutofmemoryerror", "-xbootclasspath", "-djava.system.class.loader", "-djava.security.manager", "--patch-module", "@");
    static final Set<String> FIELDS = Set.of("allow_projects", "allow_rerun", "allowed_roots", "projects_only", "allow_apps",
            "remote_hosts", "allow_attach", "attach_agents", "max_run_seconds", "max_launches", "max_wait_s", "max_build_seconds", "max_output_chars");

    public boolean allowProjects = true, allowRerun = true, projectsOnly = false, allowApps = true;
    /** Record running JVMs of this user with JFR (it loads no code into them); async-profiler only with attachAgents. */
    public boolean allowAttach = true, attachAgents = false;
    public List<String> allowedRoots = new ArrayList<>();
    public List<String> remoteHosts = new ArrayList<>();
    public double maxRunSeconds = 900, maxWaitS = 60, maxBuildSeconds = 900;
    public int maxLaunches = 60, maxOutputChars = 12_000;

    /**
     * Settings from {@code file} (TOML or JSON, optionally under [agent]), then the flags. Without any allowed folder,
     * {@code defaultRoot} (the server's working folder) is allowed, unless projects only.
     */
    public static AgentPolicy load(Path file, String defaultRoot, List<String> allowRoots, Double maxRunSeconds, boolean projectsOnly,
                                   List<String> remoteHosts) throws IOException {
        AgentPolicy p = new AgentPolicy();
        if (file != null) {
            String text = Files.readString(file);
            JsonNode data = file.toString().endsWith(".toml") ? new TomlMapper().readTree(text) : Json.parse(text);
            if (data.has("agent")) data = data.get("agent");
            Set<String> unknown = new TreeSet<>();
            data.fieldNames().forEachRemaining(k -> { if (!FIELDS.contains(k)) unknown.add(k); });
            if (!unknown.isEmpty()) throw new IllegalArgumentException("Unknown policy settings: " + String.join(", ", unknown));
            p.allowProjects = data.path("allow_projects").asBoolean(p.allowProjects);
            p.allowRerun = data.path("allow_rerun").asBoolean(p.allowRerun);
            p.projectsOnly = data.path("projects_only").asBoolean(p.projectsOnly);
            p.allowApps = data.path("allow_apps").asBoolean(p.allowApps);
            p.allowAttach = data.path("allow_attach").asBoolean(p.allowAttach);
            p.attachAgents = data.path("attach_agents").asBoolean(p.attachAgents);
            p.allowedRoots = new ArrayList<>(Json.strings(data.get("allowed_roots")));
            p.remoteHosts = new ArrayList<>(Json.strings(data.get("remote_hosts")));
            p.maxRunSeconds = data.path("max_run_seconds").asDouble(p.maxRunSeconds);
            p.maxWaitS = data.path("max_wait_s").asDouble(p.maxWaitS);
            p.maxBuildSeconds = data.path("max_build_seconds").asDouble(p.maxBuildSeconds);
            p.maxLaunches = data.path("max_launches").asInt(p.maxLaunches);
            p.maxOutputChars = data.path("max_output_chars").asInt(p.maxOutputChars);
        }
        if (allowRoots != null) p.allowedRoots.addAll(allowRoots);
        if (remoteHosts != null) p.remoteHosts.addAll(remoteHosts);
        if (maxRunSeconds != null) p.maxRunSeconds = maxRunSeconds;
        if (projectsOnly) p.projectsOnly = true;
        if (p.allowedRoots.isEmpty() && defaultRoot != null) p.allowedRoots.add(defaultRoot);
        if (p.projectsOnly) p.allowedRoots.clear();
        List<String> resolved = new ArrayList<>();
        for (String r : p.allowedRoots) resolved.add(real(Path.of(expand(r))).toString());
        p.allowedRoots = resolved;
        return p;
    }

    static String expand(String path) {
        return path.equals("~") || path.startsWith("~/") ? System.getProperty("user.home") + path.substring(1) : path;
    }

    /** The absolute path with symbolic links resolved as far as it exists (as Python's Path.resolve()). */
    static Path real(Path p) {
        Path abs = p.toAbsolutePath().normalize();
        Path existing = abs;
        List<Path> rest = new ArrayList<>();
        while (existing != null && !Files.exists(existing)) {
            rest.add(0, existing.getFileName());
            existing = existing.getParent();
        }
        if (existing == null) return abs;
        try {
            Path out = existing.toRealPath();
            for (Path part : rest) out = out.resolve(part);
            return out;
        } catch (IOException e) {
            return abs;
        }
    }

    public ObjectNode describe() {
        ObjectNode o = Json.object();
        o.put("allow_projects", allowProjects).put("allow_rerun", allowRerun);
        o.set("allowed_roots", Json.toArray(allowedRoots));
        o.put("projects_only", projectsOnly).put("allow_apps", allowApps);
        o.set("remote_hosts", Json.toArray(remoteHosts));
        o.put("allow_attach", allowAttach).put("attach_agents", attachAgents);
        o.put("max_run_seconds", maxRunSeconds).put("max_launches", maxLaunches).put("max_wait_s", maxWaitS)
                .put("max_build_seconds", maxBuildSeconds).put("max_output_chars", maxOutputChars);
        o.put("adhoc_programs", !allowedRoots.isEmpty());
        return o;
    }

    // -- checks ------------------------------------------------------------------------------------

    /** An ad-hoc program (paths given by the agent): every path must be under an allowed root. */
    public void checkApp(JsonNode app) {
        if (allowedRoots.isEmpty()) {
            throw new AgentError("policy-denied", "This server does not run programs given by path (--projects-only).")
                    .hint("Use a registered project (tool: projects) or from_session. A person can register the program with "
                            + "`tornado-perf project create PATH`.");
        }
        String cwdText = app.path("cwd").asText("");
        Path cwd = cwdText.isEmpty() ? Path.of("").toAbsolutePath() : Path.of(cwdText).toAbsolutePath();
        List<String> paths = new ArrayList<>();
        if (!cwdText.isEmpty()) paths.add(cwd.toString());
        String cp = app.path("classpath").asText("");
        if (!cp.isEmpty()) for (String part : cp.split(java.io.File.pathSeparator)) if (!part.isEmpty()) paths.add(part);
        for (String key : List.of("jar", "java_file")) if (!app.path(key).asText("").isEmpty()) paths.add(app.get(key).asText());
        if (cp.isEmpty() && app.path("jar").asText("").isEmpty() && app.path("java_file").asText("").isEmpty()) {
            throw new AgentError("invalid-argument", "app needs classpath + main_class, jar, or java_file.");
        }
        for (String p : paths) checkPath(p, cwd);
    }

    /** A path under one of the allowed folders. */
    public void checkPath(String path, Path cwd) {
        Path given = Path.of(expand(path));
        Path full = real(given.isAbsolute() ? given : (cwd == null ? Path.of("").toAbsolutePath() : cwd).resolve(given));
        for (String r : allowedRoots) if (full.startsWith(Path.of(r))) return;
        throw new AgentError("policy-denied", path + " is outside the folders this server may run programs from.")
                .hint("Allowed: " + (allowedRoots.isEmpty() ? "none (--projects-only)" : String.join(", ", allowedRoots)))
                .valid(allowedRoots);
    }

    public void checkJvmOptions(List<String> options) {
        for (String option : options) {
            String o = option.strip().toLowerCase(Locale.ROOT);
            if (DENIED_JVM_PREFIXES.stream().anyMatch(o::startsWith)) {
                throw new AgentError("policy-denied", "The JVM option " + PyFormat.repr(option)
                        + " is not allowed through the agent API (it loads or runs other code).")
                        .hint("Profilers are chosen with goal or tools, not with JVM options.");
            }
        }
    }

    public void checkLaunches(int launches) {
        if (launches > maxLaunches) {
            throw new AgentError("limit-exceeded", "This profile needs " + launches + " launches; the limit is " + maxLaunches + ".")
                    .hint("Use fewer devices, sweep values or repetitions.");
        }
    }
}
