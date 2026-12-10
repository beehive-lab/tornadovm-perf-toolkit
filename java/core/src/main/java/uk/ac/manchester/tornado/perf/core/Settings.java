// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** User settings, stored as JSON in the per-user config folder (same file as the Python app). */
public final class Settings {
    public String tornadoSdk = "";
    public String javaHome = "";
    public Map<String, String> toolPaths = new LinkedHashMap<>();
    public String sessionsDir = "";
    public List<String> remoteHosts = new ArrayList<>();
    public String remoteCommand = "tornado-perf";

    public Path sessionsPath() {
        return sessionsDir.isBlank() ? AppDirs.data().resolve("sessions") : Path.of(sessionsDir);
    }

    public Path projectsPath() { return sessionsPath().getParent().resolve("projects"); }

    public static Path defaultFile() { return AppDirs.config().resolve("settings.json"); }

    public static Settings load(Path file) {
        Settings s = new Settings();
        try {
            s.update(Json.read(file == null ? defaultFile() : file));
        } catch (IOException | RuntimeException e) {
            // missing or broken file: defaults
        }
        return s;
    }

    public void save(Path file) throws IOException {
        Json.write(file == null ? defaultFile() : file, stored());
    }

    /** Apply the known fields of {@code data} (unknown ones are ignored, as in Python). */
    public Settings update(JsonNode data) {
        if (data == null || !data.isObject()) return this;
        if (data.has("tornado_sdk")) tornadoSdk = data.get("tornado_sdk").asText("");
        if (data.has("java_home")) javaHome = data.get("java_home").asText("");
        if (data.has("sessions_dir")) sessionsDir = data.get("sessions_dir").asText("");
        if (data.has("remote_command")) remoteCommand = data.get("remote_command").asText("tornado-perf");
        if (data.has("remote_hosts")) remoteHosts = new ArrayList<>(Json.strings(data.get("remote_hosts")));
        if (data.has("tool_paths") && data.get("tool_paths").isObject()) {
            toolPaths = new LinkedHashMap<>();
            data.get("tool_paths").fields().forEachRemaining(e -> toolPaths.put(e.getKey(), e.getValue().asText()));
        }
        return this;
    }

    private ObjectNode stored() {
        ObjectNode o = Json.object();
        o.put("tornado_sdk", tornadoSdk).put("java_home", javaHome);
        ObjectNode tp = o.putObject("tool_paths");
        toolPaths.forEach(tp::put);
        o.put("sessions_dir", sessionsDir);
        o.set("remote_hosts", Json.toArray(remoteHosts));
        o.put("remote_command", remoteCommand);
        return o;
    }

    public ObjectNode toJson() {
        ObjectNode o = stored();
        o.put("sessions_path", sessionsPath().toString()).put("projects_path", projectsPath().toString());
        return o;
    }
}
