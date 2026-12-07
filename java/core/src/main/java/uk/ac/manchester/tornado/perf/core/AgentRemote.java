// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * A profile on a remote GPU server for the agent API (a port of agent/remote.py): {@code tornado-perf --json ...}
 * over the user's own ssh (only hosts the policy allows), in the background, then the session is copied here. The
 * remote tornado-perf takes the remote machine's measurement lock and its own time limits. Cancelling stops the local
 * ssh; the remote program then ends within its time limit.
 */
public final class AgentRemote {
    public static final String PREFIX = "remote-";

    public final String id = PREFIX + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    public final String host;
    final List<String> args;
    final String command;
    final SessionStore store;
    final int total;
    final long started = System.currentTimeMillis();
    volatile Process proc;
    volatile Session session;
    volatile JsonNode remote = Json.object();
    volatile AgentError error;
    volatile boolean cancelled;
    final Thread thread;

    AgentRemote(String host, List<String> args, String command, SessionStore store, int total) {
        this.host = host;
        this.args = args;
        this.command = command;
        this.store = store;
        this.total = total;
        this.thread = new Thread(this::run, id);
        this.thread.setDaemon(true);
    }

    AgentRemote start() {
        thread.start();
        return this;
    }

    public boolean running() { return thread.isAlive(); }

    public void cancel() {
        cancelled = true;
        Process p = proc;
        if (p != null && p.isAlive()) p.destroy();
        try {
            thread.join(15_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    void run() {
        try {
            List<String> all = new ArrayList<>(List.of("--json"));
            all.addAll(args);
            Process p = new ProcessBuilder(Remote.remote(host, command, all)).start();
            proc = p;
            CompletableFuture<byte[]> err = CompletableFuture.supplyAsync(() -> {
                try {
                    return p.getErrorStream().readAllBytes();
                } catch (IOException e) {
                    return new byte[0];
                }
            });
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor();
            String errText = new String(err.join(), StandardCharsets.UTF_8);
            if (cancelled) {
                error = new AgentError("cannot-run", "Cancelled; the run on " + host + " ends within its time limit.");
                return;
            }
            JsonNode data;
            try {
                data = Json.MAPPER.readTree(out);
                if (data == null || !data.isObject()) throw new IOException("not a JSON object");
            } catch (IOException e) {
                String text = (errText.isBlank() ? out : errText).strip();
                error = new AgentError("cannot-run", "tornado-perf failed on " + host + ": " + text.substring(Math.max(0, text.length() - 600)))
                        .hint("Is tornado-perf installed there (settings: remote_command)?");
                return;
            }
            if (data.has("error")) {
                ObjectNode d = Json.object();
                d.put("remote_error_code", data.path("error_code").asText("error"));
                error = new AgentError("cannot-run", host + ": " + data.get("error").asText()).details(d);
                return;
            }
            remote = data;
            String folder = data.path("folder").asText("");
            if (folder.isEmpty()) {
                error = new AgentError("cannot-run", "The remote command did not produce a session.");
                return;
            }
            session = Remote.fetch(host, folder, store);
        } catch (IOException | RuntimeException e) {
            error = new AgentError("cannot-run", host + ": " + (e.getMessage() == null ? e.toString() : e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            error = new AgentError("cannot-run", host + ": interrupted");
        }
    }
}
