// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

import javafx.application.Platform;
import javafx.scene.web.WebEngine;
import uk.ac.manchester.tornado.perf.core.Json;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The page's link to Java. app.js talks to window.pywebview.api (the name the page was written with);
 * the shim below gives it the same surface: every call returns a Promise, the Java side runs on
 * a worker thread (never blocking the UI) and resolves it with the JSON result.
 */
public final class Bridge {
    static final String SHIM = """
            (function () {
              const pending = new Map();
              let next = 1;
              window.__javaResolve = (id, json) => {
                const p = pending.get(id); pending.delete(id);
                if (p) p(JSON.parse(json));
              };
              const api = new Proxy({}, { get: (_, name) => (...args) => new Promise((resolve) => {
                const id = next++; pending.set(id, resolve);
                window.javaBridge.call(id, String(name), JSON.stringify(args));
              }) });
              window.pywebview = { api, java: true };
              window.dispatchEvent(new Event("pywebviewready"));
            })();
            """;

    private final WebEngine engine;
    private final Api api;
    private final ExecutorService workers = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "bridge");
        t.setDaemon(true);
        return t;
    });

    Bridge(WebEngine engine, Api api) {
        this.engine = engine;
        this.api = api;
    }

    /** Called from JavaScript. */
    public void call(int id, String name, String argsJson) {
        workers.submit(() -> {
            String result = Json.compact(api.invoke(name, Json.parse(argsJson)));
            Platform.runLater(() -> engine.executeScript("window.__javaResolve(" + id + ", " + Json.compact(result) + ")"));
        });
    }

    void shutdown() { workers.shutdownNow(); }
}
