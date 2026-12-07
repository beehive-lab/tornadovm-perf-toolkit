// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A Model Context Protocol server over stdio for the agent API (a port of agent/mcp.py): {@code tornado-perf mcp}.
 * JSON-RPC 2.0, one message per line on stdin/stdout, no network port. initialize, ping, tools/list, tools/call,
 * resources/list, resources/templates/list, resources/read; notifications/progress while a call waits for a run;
 * notifications/cancelled stops waiting for that call (the run goes on; the cancel tool stops it). Calls run on
 * worker threads; when stdin closes, calls in progress answer, then every running profile is stopped.
 */
public final class McpServer {
    static final List<String> PROTOCOL_VERSIONS = List.of("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05");
    static final String INSTRUCTIONS = """
            TornadoVM Performance Toolkit: profile Java programs that use TornadoVM on GPUs, CPUs and plain Java.
            A profiling loop:
            1. environment (devices = target keys, installed profilers, limits) and goals (what can be found out).
            2. start_profile with a goal (quick first), a target and a program (project id, from_session, or app).
               It returns a session id; job_status waits and returns the result.
            3. The result has a time breakdown, ranked findings and next_actions: ready-made calls of these tools
               (another goal, other devices, an input-size sweep, more repetitions). Follow them or choose.
            4. To change code: findings with finding=<id> gives prompt_context, the affected Java methods and an
               example. Edit and rebuild the program, then rerun the session: the result has a before/after diff
               ('significant' says whether it beats the measurement noise; use repeat >= 3).
            5. baseline set pins a good run; later runs compare with it.
            One profile runs at a time; errors have a code, valid values and often a fix (a call to make instead).""";

    final AgentApi api;
    final PrintStream out;
    final ExecutorService pool = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "mcp");
        t.setDaemon(true);
        return t;
    });
    final Map<String, AtomicBoolean> cancels = new ConcurrentHashMap<>();
    final Set<String> clientCancelled = ConcurrentHashMap.newKeySet();
    final ArrayNode tools = AgentApi.toolDefinitions();
    final String version;

    public McpServer(AgentApi api, PrintStream out, String version) {
        this.api = api;
        this.out = out;
        this.version = version;
    }

    synchronized void send(JsonNode message) {
        out.println(Json.compact(message));
        out.flush();
    }

    static String key(JsonNode id) { return id == null ? "null" : id.toString(); }

    public int serve(BufferedReader in) throws IOException {
        try {
            String line;
            while ((line = in.readLine()) != null) {
                line = line.strip();
                if (line.isEmpty()) continue;
                JsonNode msg;
                try {
                    msg = Json.MAPPER.readTree(line);
                } catch (IOException e) {
                    send(error(null, -32700, "Parse error"));
                    continue;
                }
                if (msg.isArray()) {  // batches were removed from the protocol (2025-06-18)
                    send(error(null, -32600, "Batches are not supported"));
                    continue;
                }
                dispatch(msg);
            }
        } finally {
            // stdin closed: calls in flight stop waiting and answer with what they have; then every run is stopped
            cancels.values().forEach(c -> c.set(true));
            pool.shutdown();
            try {
                pool.awaitTermination(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            api.shutdown(15_000);
        }
        return 0;
    }

    static ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode o = Json.object();
        o.put("jsonrpc", "2.0");
        if (id == null) o.putNull("id"); else o.set("id", id);
        o.putObject("error").put("code", code).put("message", message);
        return o;
    }

    static ObjectNode response(JsonNode id, JsonNode result) {
        ObjectNode o = Json.object();
        o.put("jsonrpc", "2.0");
        o.set("id", id);
        o.set("result", result);
        return o;
    }

    void dispatch(JsonNode msg) {
        String method = msg.path("method").asText(null);
        JsonNode id = msg.get("id");
        JsonNode params = msg.path("params").isObject() ? msg.get("params") : Json.object();
        if (method == null) return;  // a response to a request we never send
        if (id == null || id.isNull()) {  // a notification
            if (method.equals("notifications/cancelled")) {
                String k = key(params.get("requestId"));
                AtomicBoolean c = cancels.get(k);
                if (c != null) {
                    clientCancelled.add(k);
                    c.set(true);
                }
            }
            return;
        }
        if (method.equals("tools/call")) {
            AtomicBoolean cancelled = new AtomicBoolean();
            cancels.put(key(id), cancelled);
            pool.submit(() -> callTool(id, params, cancelled));
            return;
        }
        try {
            send(response(id, handle(method, params)));
        } catch (RpcError e) {
            send(error(id, e.code, e.getMessage()));
        } catch (RuntimeException | IOException e) {
            send(error(id, -32603, String.valueOf(e.getMessage())));
        }
    }

    static final class RpcError extends RuntimeException {
        final int code;

        RpcError(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    JsonNode handle(String method, JsonNode params) throws IOException {
        switch (method) {
            case "initialize" -> {
                String asked = params.path("protocolVersion").asText("");
                ObjectNode o = Json.object();
                o.put("protocolVersion", PROTOCOL_VERSIONS.contains(asked) ? asked : PROTOCOL_VERSIONS.get(0));
                ObjectNode caps = o.putObject("capabilities");
                caps.putObject("tools").put("listChanged", false);
                caps.putObject("resources").put("listChanged", false);
                o.putObject("serverInfo").put("name", "tornado-perf").put("title", "TornadoVM Performance Toolkit").put("version", version);
                o.put("instructions", INSTRUCTIONS);
                return o;
            }
            case "ping" -> {
                return Json.object();
            }
            case "tools/list" -> {
                ObjectNode o = Json.object();
                o.set("tools", tools);
                return o;
            }
            case "resources/list" -> {
                ObjectNode o = Json.object();
                ArrayNode items = o.putArray("resources");
                items.addObject().put("uri", "tornado-perf://goals").put("name", "goals").put("mimeType", "application/json").put("description", "Profiling goals");
                items.addObject().put("uri", "tornado-perf://environment").put("name", "environment").put("mimeType", "application/json")
                        .put("description", "Devices, tools and limits");
                api.sessions.list().stream().limit(20).forEach(s -> items.addObject().put("uri", "tornado-perf://session/" + s.id()).put("name", s.id())
                        .put("mimeType", "application/json").put("description", s.kind() + " " + s.status() + ": " + s.name()));
                return o;
            }
            case "resources/templates/list" -> {
                ObjectNode o = Json.object();
                ArrayNode t = o.putArray("resourceTemplates");
                t.addObject().put("uriTemplate", "tornado-perf://session/{id}").put("name", "session").put("mimeType", "application/json")
                        .put("description", "A session in full (configuration, passes, summaries, artifacts)");
                t.addObject().put("uriTemplate", "tornado-perf://session/{id}/advice").put("name", "advice").put("mimeType", "application/json")
                        .put("description", "All findings of a session in full (the CLI contract's advice document)");
                return o;
            }
            case "resources/read" -> {
                String uri = params.path("uri").asText("");
                ObjectNode o = Json.object();
                o.putArray("contents").addObject().put("uri", uri).put("mimeType", "application/json").put("text", readResource(uri));
                return o;
            }
            default -> throw new RpcError(-32601, "Method not found: " + method);
        }
    }

    String readResource(String uri) throws IOException {
        String prefix = "tornado-perf://";
        if (!uri.startsWith(prefix)) throw new RpcError(-32602, "Unknown resource " + uri);
        String[] path = uri.substring(prefix.length()).split("/");
        try {
            if (path.length == 1 && path[0].equals("goals")) return Json.compact(api.call("goals", Json.object(), null, null));
            if (path.length == 1 && path[0].equals("environment")) return Json.compact(api.env().toJson());
            if (path.length == 2 && path[0].equals("session")) return Json.compact(api.session(path[1]).json());
            if (path.length == 3 && path[0].equals("session") && path[2].equals("advice")) {
                return Json.compact(Advisor.adviseSession(api.sessions, api.session(path[1]).id(), null));
            }
        } catch (AgentError e) {
            throw new RpcError(-32602, e.getMessage());
        }
        throw new RpcError(-32602, "Unknown resource " + uri);
    }

    void callTool(JsonNode id, JsonNode params, AtomicBoolean cancelled) {
        String k = key(id);
        try {
            String name = params.path("name").asText("");
            boolean known = false;
            for (JsonNode t : tools) if (t.path("name").asText().equals(name)) known = true;
            if (!known) {
                send(error(id, -32602, "Unknown tool: " + name));
                return;
            }
            JsonNode token = params.path("_meta").get("progressToken");
            AgentApi.Progress progress = null;
            if (token != null && !token.isNull()) {
                String[] last = {null};
                progress = (done, total, message) -> {
                    String value = done + "|" + total + "|" + message;
                    if (value.equals(last[0])) return;
                    last[0] = value;
                    ObjectNode note = Json.object();
                    note.put("jsonrpc", "2.0").put("method", "notifications/progress");
                    ObjectNode p = note.putObject("params");
                    p.set("progressToken", token);
                    if (done == Math.rint(done)) p.put("progress", (long) done); else p.put("progress", done);
                    p.put("message", message);
                    if (total != null) p.put("total", total);
                    send(note);
                };
            }
            ObjectNode result;
            boolean isError;
            try {
                result = api.call(name, params.path("arguments").isObject() ? params.get("arguments") : Json.object(), progress, cancelled::get);
                isError = false;
            } catch (AgentError e) {
                result = Json.object();
                result.put("agent_api", AgentApi.AGENT_API_VERSION);
                result.set("error", e.toJson());
                isError = true;
            } catch (RuntimeException e) {
                e.printStackTrace(System.err);  // stdout carries only protocol messages
                result = Json.object();
                result.put("agent_api", AgentApi.AGENT_API_VERSION);
                result.putObject("error").put("code", "internal").put("message", String.valueOf(e.getMessage())).put("retryable", false);
                isError = true;
            }
            result = AgentApi.trim(result, api.policy.maxOutputChars);
            if (clientCancelled.contains(k)) return;  // the client no longer waits for an answer
            ObjectNode r = Json.object();
            r.putArray("content").addObject().put("type", "text").put("text", Json.compact(result));
            r.set("structuredContent", result);
            r.put("isError", isError);
            send(response(id, r));
        } finally {
            cancels.remove(k);
            clientCancelled.remove(k);
        }
    }
}
