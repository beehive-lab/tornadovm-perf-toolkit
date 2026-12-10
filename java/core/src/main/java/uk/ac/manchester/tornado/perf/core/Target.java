// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Locale;

/** An execution target: one TornadoVM device, or the plain-JVM baseline. */
public final class Target {
    public String backend, vendor, deviceType, name, deviceId = "", runtime = "";
    public boolean isDefault;

    public Target(String backend, String vendor, String deviceType, String name) {
        this.backend = backend;
        this.vendor = vendor;
        this.deviceType = deviceType;
        this.name = name;
    }

    public static final Target JAVA_BASELINE = new Target("java", "other", "jvm", "JVM (no acceleration)");

    public String key() { return deviceId.isEmpty() ? backend : backend + ":" + deviceId; }

    public String label() {
        if (backend.equals("java")) return "Plain Java (baseline)";
        return backend.toUpperCase(Locale.ROOT) + (deviceId.isEmpty() ? "" : " " + deviceId) + " · " + name;
    }

    public ObjectNode toJson() {
        ObjectNode o = Json.object();
        o.put("backend", backend).put("vendor", vendor).put("device_type", deviceType).put("name", name)
                .put("device_id", deviceId).put("runtime", runtime).put("is_default", isDefault)
                .put("key", key()).put("label", label());
        return o;
    }

    public static Target fromJson(JsonNode n) {
        Target t = new Target(Json.text(n, "backend"), Json.text(n, "vendor"), Json.text(n, "device_type"),
                Json.text(n, "name"));
        t.deviceId = Json.text(n, "device_id");
        t.runtime = Json.text(n, "runtime");
        t.isDefault = n != null && n.path("is_default").asBoolean(false);
        return t;
    }
}
