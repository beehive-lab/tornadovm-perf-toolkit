// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

/**
 * Errors in words an agent can act on (a port of agent/errors.py): a stable code, what went wrong, what to do
 * instead, the valid values when a value was wrong, and, where there is one, the call that fixes it.
 */
public final class AgentError extends RuntimeException {
    /** code -> retrying the same call later can succeed. */
    public static final Map<String, Boolean> CODES = Map.ofEntries(
            Map.entry("invalid-argument", false), Map.entry("unknown-tool", false), Map.entry("unknown-target", false),
            Map.entry("unknown-goal", false), Map.entry("unknown-session", false), Map.entry("unknown-project", false),
            Map.entry("unknown-finding", false), Map.entry("goal-needs-kind", false), Map.entry("app-missing", false),
            Map.entry("cannot-run", false), Map.entry("build-failed", false), Map.entry("policy-denied", false),
            Map.entry("untrusted-session", false), Map.entry("limit-exceeded", false), Map.entry("busy", true),
            Map.entry("not-finished", true), Map.entry("internal", false));

    public final String code;
    public String hint = "";
    public List<String> valid;
    public JsonNode fix;
    public ObjectNode details;

    public AgentError(String code, String message) {
        super(message);
        if (!CODES.containsKey(code)) throw new IllegalArgumentException(code);
        this.code = code;
    }

    public AgentError hint(String h) { this.hint = h; return this; }

    public AgentError valid(List<String> v) { this.valid = v; return this; }

    public AgentError fix(String tool, ObjectNode arguments) {
        ObjectNode f = Json.object();
        f.put("tool", tool);
        f.set("arguments", arguments);
        this.fix = f;
        return this;
    }

    public AgentError details(ObjectNode d) { this.details = d; return this; }

    public ObjectNode toJson() {
        ObjectNode o = Json.object();
        o.put("code", code).put("message", getMessage()).put("retryable", CODES.get(code));
        if (!hint.isEmpty()) o.put("hint", hint);
        if (valid != null) o.set("valid", Json.toArray(valid));
        if (fix != null) o.set("fix", fix);
        if (details != null && !details.isEmpty()) o.set("details", details);
        return o;
    }
}
