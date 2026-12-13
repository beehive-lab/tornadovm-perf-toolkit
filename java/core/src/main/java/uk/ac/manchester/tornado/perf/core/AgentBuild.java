// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * Build a registered Maven or Gradle project before a run. The command comes from the
 * project (its wrapper, else mvn/gradle on PATH), never from the agent; a failed build is an error with the
 * compiler's messages.
 */
public final class AgentBuild {
    private AgentBuild() {}

    static final Pattern PROBLEM = Pattern.compile("^\\[ERROR\\]|\\berror:|^e: |FAILURE|BUILD FAILED|What went wrong|Could not ",
            Pattern.CASE_INSENSITIVE);

    public static List<String> buildCommand(ObjectNode project) {
        Path folder = Path.of(project.path("folder").asText(""));
        String source = project.path("source").asText("");
        if (source.equals("maven")) {
            List<String> mvn = Projects.tool(folder, "mvnw", "mvn");
            if (mvn.isEmpty()) return List.of();
            List<String> c = new ArrayList<>(mvn);
            c.addAll(List.of("-q", "-DskipTests", "compile"));
            return c;
        }
        if (source.equals("gradle")) {
            List<String> gradle = Projects.tool(folder, "gradlew", "gradle");
            if (gradle.isEmpty()) return List.of();
            List<String> c = new ArrayList<>(gradle);
            c.addAll(List.of("-q", "classes"));
            return c;
        }
        return List.of();
    }

    /** Run the project's build; returns {command, seconds} or throws build-failed. */
    public static ObjectNode build(ObjectNode project, double timeoutS, BooleanSupplier cancelled) {
        List<String> command = buildCommand(project);
        String source = project.path("source").asText(""), name = project.path("name").asText("");
        if (command.isEmpty()) {
            if (source.equals("maven") || source.equals("gradle")) {
                throw new AgentError("cannot-run", "No " + source + " to build " + name + " (no wrapper in the project and none on PATH).");
            }
            throw new AgentError("invalid-argument", "Project " + project.path("id").asText() + " is a " + source
                    + " project: there is nothing to build.").hint("Only Maven and Gradle projects are built.");
        }
        long start = System.nanoTime();
        Process proc;
        try {
            proc = new ProcessBuilder(command).directory(Path.of(project.path("folder").asText(".")).toFile()).redirectErrorStream(true).start();
        } catch (IOException e) {
            throw new AgentError("cannot-run", "Could not start the build: " + e.getMessage());
        }
        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        Thread reader = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) lines.add(line);
            } catch (IOException ignored) {
                Log.swallowed(ignored);
                // the build ended
            }
        }, "build-output");
        reader.setDaemon(true);
        reader.start();
        boolean timedOut = false;
        try {
            while (!proc.waitFor(100, TimeUnit.MILLISECONDS)) {
                double elapsed = (System.nanoTime() - start) / 1e9;
                if (elapsed > timeoutS || cancelled.getAsBoolean()) {
                    timedOut = elapsed > timeoutS;
                    Runner.stopTree(proc, 10);
                    break;
                }
            }
            reader.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Runner.stopTree(proc, 5);
        }
        String shown = String.join(" ", command);
        List<String> all;
        synchronized (lines) { all = new ArrayList<>(lines); }
        if (timedOut) {
            ObjectNode d = Json.object();
            d.put("command", shown);
            d.set("output", Json.toArray(tail(all)));
            throw new AgentError("build-failed", "The build did not finish within " + Math.round(timeoutS) + " s: " + shown).details(d);
        }
        int code = proc.isAlive() ? -1 : proc.exitValue();
        if (code != 0) {
            ObjectNode d = Json.object();
            d.put("command", shown);
            d.set("problems", Json.toArray(all.stream().filter(x -> PROBLEM.matcher(x).find()).map(String::stripTrailing).limit(30).toList()));
            d.set("output", Json.toArray(tail(all)));
            throw new AgentError("build-failed", "The build failed (exit code " + code + "): " + shown)
                    .hint("Fix the errors and run again (with build: true).").details(d);
        }
        ObjectNode o = Json.object();
        o.put("command", shown).put("seconds", Math.round((System.nanoTime() - start) / 1e8) / 10.0);
        return o;
    }

    static List<String> tail(List<String> lines) {
        List<String> kept = lines.stream().filter(x -> !x.isBlank()).map(x -> x.stripTrailing().length() > 300
                ? x.stripTrailing().substring(0, 300) : x.stripTrailing()).toList();
        return kept.subList(Math.max(0, kept.size() - 20), kept.size());
    }
}
