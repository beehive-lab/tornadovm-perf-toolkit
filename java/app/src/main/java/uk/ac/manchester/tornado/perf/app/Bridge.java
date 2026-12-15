// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

import com.fasterxml.jackson.databind.JsonNode;
import uk.ac.manchester.tornado.perf.core.Json;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The page's link to Java. app.js talks to window.pywebview.api (the name the page was written with); the shim below
 * gives it that surface on top of one bound function, {@code window.__tpkCall(name, args)}: every call returns a
 * Promise, the Java side runs on a worker thread (never blocking the window) and resolves it with the JSON result.
 */
final class Bridge {
    static final String SHIM = """
            (function () {
              const api = new Proxy({}, { get: (_, name) => (...args) => window.__tpkCall(String(name), args) });
              window.pywebview = { api, java: true };
              const ready = () => window.dispatchEvent(new Event("pywebviewready"));
              if (document.readyState === "loading") document.addEventListener("DOMContentLoaded", ready, { once: true });
              else ready();
            })();
            """;

    private final Webview window;
    private final Api api;
    private final ExecutorService workers = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "bridge");
        t.setDaemon(true);
        return t;
    });

    Bridge(Webview window, Api api) {
        this.window = window;
        this.api = api;
    }

    void install() {
        window.bind("__tpkCall", (id, request) -> {
            JsonNode req = Json.parse(request);  // [name, [args...]]
            String name = req.path(0).asText();
            JsonNode args = req.path(1).isArray() ? req.path(1) : Json.array();
            workers.submit(() -> {
                try {
                    window.answer(id, 0, Json.compact(api.invoke(name, args)));
                } catch (RuntimeException | Error e) {  // the page's Promise must settle, or it waits forever
                    window.answer(id, 1, quote(name + ": " + e));
                }
            });
            return null;  // answered by the worker
        });
        window.init(SHIM);
    }

    void shutdown() { workers.shutdownNow(); }

    /** The arguments of a bound call ({@code ["a", 2, null]}) as text; null for JSON null. */
    static String[] args(String request) {
        JsonNode n = Json.parse(request);
        String[] out = new String[n.size()];
        for (int i = 0; i < n.size(); i++) out[i] = n.get(i).isNull() ? null : n.get(i).asText();
        return out;
    }

    static String quote(String s) { return Json.compact(Json.MAPPER.getNodeFactory().textNode(s)); }
}
