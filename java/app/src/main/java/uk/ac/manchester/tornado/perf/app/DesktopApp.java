// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

import uk.ac.manchester.tornado.perf.core.Json;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The desktop window: the toolkit's UI (HTML/CSS/JS in the resources tornado-perf/web) from local files in the
 * operating system's own web view ({@link Webview}), talking to Java through {@link Bridge}. No server, no network.
 *
 * <p>Options: --settings FILE, --verbose, --devtools (the web view's inspector), --theme light|dark, --view VIEW, --eval JS,
 * --self-test (load the page, call the bridge, print the result, exit), --test-page (does the web view work here?).
 */
final class DesktopApp {
    static final String TITLE = "TornadoVM Performance Toolkit";

    /** Script errors and rejected promises go to the terminal. */
    static final String REPORT_ERRORS = """
            window.addEventListener("error", (e) => window.__tpkLog("Script error: " + e.message + " at "
              + (e.filename || "") + ":" + (e.lineno || "")));
            window.addEventListener("unhandledrejection", (e) => window.__tpkLog("Unhandled: "
              + (e.reason && e.reason.message ? e.reason.message : e.reason)));
            window.addEventListener("load", () => window.__tpkLoaded(document.querySelectorAll("#nav button").length,
              document.body ? document.body.innerText.length : -1, typeof Plotly, typeof go, innerWidth, innerHeight));
            """;

    private final List<String> args;
    private final boolean verbose;
    private volatile boolean loaded;

    private DesktopApp(String[] args) {
        this.args = List.of(args);
        this.verbose = has("--verbose");
    }

    String option(String name) {
        int i = args.indexOf(name);
        return i >= 0 && i + 1 < args.size() ? args.get(i + 1) : null;
    }

    boolean has(String name) { return args.contains(name); }

    public static void main(String[] args) {
        if (NativeDesktop.MAC && System.getenv("JAVA_STARTED_ON_FIRST_THREAD_" + ProcessHandle.current().pid()) == null) {
            System.err.println("[tornado-perf] On macOS the window must run on the first thread: start Java with -XstartOnFirstThread "
                    + "(the launchers bin/tornadovm-perf-toolkit and java/run.sh do this).");
            System.exit(2);
        }
        System.exit(new DesktopApp(args).run());
    }

    int run() {
        String settings = option("--settings");
        Api api = new Api(settings == null ? null : Path.of(settings), new NativeDesktop());
        Path web = WebAssets.prepare();
        Webview w;
        try {
            w = new Webview(has("--devtools"));
        } catch (IllegalStateException e) {
            System.err.println("[tornado-perf] " + e.getMessage());
            if (has("--self-test")) System.out.println("{\"ok\": false, \"error\": " + Bridge.quote(e.getMessage()) + "}");
            else if (System.console() == null) cannotStart(api, e.getMessage());  // started from a menu: nobody reads stderr
            return 1;
        }
        w.title(TITLE);
        w.size(900, 600, Webview.HINT_MIN);
        w.size(1400, 900, Webview.HINT_NONE);
        Bridge bridge = new Bridge(w, api);
        CountDownLatch pageLoaded = new CountDownLatch(1);
        int[] exit = {0};
        w.bind("__tpkLog", (id, request) -> {
            System.err.println("[tornado-perf] " + String.join(" ", Bridge.args(request)));
            return "null";
        });
        w.bind("__tpkLoaded", (id, request) -> {
            String[] a = Bridge.args(request);
            loaded = true;
            System.err.println("[tornado-perf] Page loaded: " + a[0] + " navigation buttons, " + a[1] + " characters of text, window "
                    + a[4] + "x" + a[5]);
            if (!"function".equals(a[3])) System.err.println("[tornado-perf] The UI script (app.js) did not load: the page stays empty.");
            if (!"object".equals(a[2])) System.err.println("[tornado-perf] The charts library (plotly.min.js) did not load.");
            pageLoaded.countDown();
            return "null";
        });
        if (has("--test-page")) {
            w.html("<html><body style='font:20px sans-serif;padding:40px'><h1>The web view works</h1><p>Java "
                    + System.getProperty("java.version") + "</p><script>window.__tpkLoaded(0, 0, '', '', innerWidth, innerHeight)</script></body></html>");
        } else {
            bridge.install();
            w.init(REPORT_ERRORS);
            Menus.register(api, Menus.build(new Menus.Actions(api, new Page(w)), System.getProperty("os.name")));
            w.navigate(web.resolve("index.html").toUri().toString());
        }
        System.err.println("[tornado-perf] UI from " + web + " | system web view | Java " + System.getProperty("java.version") + " | "
                + System.getProperty("os.name") + " " + System.getProperty("os.arch"));
        Thread after = new Thread(() -> afterLoad(w, pageLoaded, exit), "after-load");
        after.setDaemon(true);
        after.start();
        w.run();
        bridge.shutdown();
        w.close();
        return exit[0];
    }

    /**
     * The window cannot start and there is no terminal (started from the desktop menu or a shortcut): say why in a system
     * dialog, and offer the newest session as an HTML report in the browser, so the results can still be seen.
     */
    static void cannotStart(Api api, String message) {
        List<uk.ac.manchester.tornado.perf.core.Session> sessions = List.of();
        try {
            sessions = api.store().list();
        } catch (RuntimeException e) {
            uk.ac.manchester.tornado.perf.core.Log.swallowed(e);
        }
        String text = "The window of the TornadoVM Performance Toolkit cannot start.\n\n" + message
                + (sessions.isEmpty() ? "" : "\n\nYou can still look at your newest session (" + sessions.get(0).name() + ") as a report in your browser.");
        boolean report = NativeDesktop.problem(TITLE, text, sessions.isEmpty() ? null : "Open the report");
        if (!report) return;
        try {
            java.nio.file.Path file = java.nio.file.Files.createTempFile("tornado-perf-report-", ".html");
            java.nio.file.Files.writeString(file, uk.ac.manchester.tornado.perf.cli.Report.renderSession(api.store(), sessions.get(0).id(), null));
            NativeDesktop.openWithSystem(file.toString());
        } catch (java.io.IOException | RuntimeException e) {
            System.err.println("[tornado-perf] No report: " + e.getMessage());
        }
    }

    /** Waits for the page, then applies --theme / --view and runs --self-test. */
    private void afterLoad(Webview w, CountDownLatch pageLoaded, int[] exit) {
        boolean selfTest = has("--self-test");
        try {
            if (!pageLoaded.await(60, TimeUnit.SECONDS)) {
                System.err.println("[tornado-perf] The page has not loaded after 60 s. Start with --verbose and --devtools to see why.");
                if (selfTest) {
                    System.out.println("{\"ok\": false, \"error\": \"the page did not load\"}");
                    exit[0] = 1;
                    w.terminate();
                }
                return;
            }
        } catch (InterruptedException e) {
            return;
        }
        w.evalForResult("new Promise(r => setTimeout(() => r(1), 300))");  // the page's own first view (boot) comes first
        String theme = option("--theme");
        if (theme != null) w.eval("setTheme(" + Bridge.quote("dark".equals(theme) ? "dark" : "light") + ")");
        String view = option("--view");
        if (view != null) w.eval("go(" + Bridge.quote(view) + ")");
        String script = option("--eval");
        if (script != null) {
            String value = w.evalForResult(script);
            if (verbose) System.err.println("[tornado-perf] --eval: " + value);
        }
        if (has("--self-test")) {
            String bridgeResult = w.evalForResult("window.pywebview.api.list_sessions().then(r => JSON.stringify({sessions: (r.sessions || []).length, "
                    + "error: r.error || null}))");
            String nav = w.evalForResult("document.querySelectorAll('#nav button').length");
            String menus = w.evalForResult("document.querySelectorAll('#menubar > button').length");
            boolean ok = bridgeResult != null && !bridgeResult.contains("\"error\":\"") && nav != null && Integer.parseInt(nav) > 0;
            System.out.println("{\"ok\": " + ok + ", \"page\": {\"nav_buttons\": " + nav + ", \"menus\": " + menus + "}, \"bridge\": "
                    + (bridgeResult == null ? "null" : bridgeResult) + "}");
            exit[0] = ok ? 0 : 1;
            w.terminate();
        } else if (verbose) {
            System.err.println("[tornado-perf] Ready.");
        }
    }

    /** The page as the menu actions see it: scripts run in the web view, the caller waits for the value. */
    static final class Page implements Menus.Page {
        private final Webview w;

        Page(Webview w) { this.w = w; }

        @Override
        public Object js(String code) { return w.evalForResult(code); }

        @Override
        public void quit() { w.terminate(); }

        @Override
        public void openUrl(String url) { NativeDesktop.openWithSystem(url); }
    }

    static String json(Object o) { return Json.compact(o); }
}
