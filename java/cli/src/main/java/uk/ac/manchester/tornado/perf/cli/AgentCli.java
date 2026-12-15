// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.cli;

import uk.ac.manchester.tornado.perf.core.PyJson;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import uk.ac.manchester.tornado.perf.core.AgentApi;
import uk.ac.manchester.tornado.perf.core.AgentError;
import uk.ac.manchester.tornado.perf.core.AgentPolicy;
import uk.ac.manchester.tornado.perf.core.Json;
import uk.ac.manchester.tornado.perf.core.McpServer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

/** {@code tornado-perf mcp} and {@code tornado-perf agent tools|call}. */
final class AgentCli {
    private AgentCli() {}

    @SuppressWarnings("unchecked")
    static AgentApi api(Cli cli, boolean waitForever) throws IOException {
        Object maxRun = cli.a.get("max_run_seconds");
        AgentPolicy policy = AgentPolicy.load(cli.a.get("policy") == null ? null : Path.of((String) cli.a.get("policy")),
                Path.of("").toAbsolutePath().toString(), (List<String>) cli.a.get("allow_root"),
                maxRun == null ? null : ((Number) maxRun).doubleValue(), Boolean.TRUE.equals(cli.a.get("projects_only")),
                (List<String>) cli.a.get("allow_host"));
        return new AgentApi(cli.settings, policy, waitForever);
    }

    static String version() { return uk.ac.manchester.tornado.perf.core.Version.TOOLKIT; }

    /** MCP server for AI agents on stdin/stdout (no network port); anything else printed goes to stderr. */
    static int mcp(Cli cli) throws IOException {
        AgentApi api = api(cli, false);
        System.setOut(System.err);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        // MCP is UTF-8 both ways; a console's own encoding (e.g. a Windows code page: '·' as byte 0xb7) breaks clients
        java.io.PrintStream out = cli.out.charset().equals(StandardCharsets.UTF_8) ? cli.out
                : new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true, StandardCharsets.UTF_8);
        return new McpServer(api, out, version()).serve(in);
    }

    /** The agent API's tools from the command line: one call; a run it starts is waited for. */
    static int agent(Cli cli) throws IOException {
        if ("tools".equals(cli.a.get("action"))) {
            ObjectNode data = Json.object();
            data.put("agent_api", AgentApi.AGENT_API_VERSION);
            data.set("tools", AgentApi.toolDefinitions());
            StringBuilder text = new StringBuilder();
            for (JsonNode t : AgentApi.toolDefinitions()) {
                if (text.length() > 0) text.append('\n');
                text.append(Cli.ljust(t.get("name").asText(), 14)).append(' ').append(t.get("description").asText());
            }
            cli.emit(data, text.toString());
            return 0;
        }
        String tool = (String) cli.a.get("tool");
        if (tool == null || tool.isEmpty()) {
            throw new IllegalArgumentException("Name the tool: tornado-perf agent call TOOL '{...}' (see `tornado-perf agent tools`).");
        }
        String text = (String) cli.a.get("arguments");
        JsonNode arguments;
        try {
            arguments = text == null || text.isEmpty() ? Json.object() : Json.MAPPER.readTree(text);
        } catch (IOException e) {
            arguments = null;
        }
        if (arguments == null || !arguments.isObject()) {
            throw new IllegalArgumentException("The arguments are not one JSON object (see `tornado-perf agent tools` for each tool's arguments).");
        }
        AgentApi api = api(cli, true);
        ObjectNode result;
        try {
            result = api.call(tool, arguments, null, null);
        } catch (AgentError e) {
            if (cli.json) {
                ObjectNode o = Json.object();
                o.put("contract", Cli.CONTRACT_VERSION).put("error", e.getMessage()).put("error_code", e.code);
                o.set("error_detail", e.toJson());
                cli.out.println(PyJson.pyJson(o, 2));
            } else {
                cli.err.println("error [" + e.code + "]: " + e.getMessage() + (e.hint.isEmpty() ? "" : "\n  " + e.hint));
            }
            return 1;
        } finally {
            api.shutdown(15_000);
        }
        if (!Boolean.TRUE.equals(cli.a.get("full"))) result = AgentApi.trim(result, api.policy.maxOutputChars);
        cli.emit(result, PyJson.pyJson(result, 2));
        return 0;
    }
}
