// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.concurrent.Worker;
import javafx.scene.Scene;
import javafx.scene.image.Image;
import javafx.scene.image.PixelReader;
import javafx.scene.image.WritableImage;
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebView;
import javafx.stage.DirectoryChooser;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import javafx.util.Duration;
import netscape.javascript.JSObject;
import uk.ac.manchester.tornado.perf.core.AppDirs;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/**
 * The desktop window: a JavaFX WebView showing the toolkit's UI (HTML/CSS/JS in the resources tornado-perf/web)
 * from local files, talking to Java through {@link Bridge}. No server, no network.
 *
 * Options: --settings FILE, --self-test (load the page, call the bridge, print the result, exit),
 * --screenshot FILE [--view VIEW | --eval JS] [--theme light|dark] (save a picture of the window and exit).
 */
public final class ToolkitApp extends Application {
    private Bridge bridge;
    private WebView view;
    private Stage stage;
    private boolean verbose;
    private volatile boolean loaded;
    private Path dataFolder;  // the WebView's saved data (theme), null with --webview-data
    /** The WebView's data folder. Renamed from "webview" when a damaged one (a start killed while it
     *  was written) made every start hang on macOS: the old folder is left behind. */
    static final String DATA_FOLDER = "webview-data";
    /** Exit code asking run.sh to start the app again (the damaged data folder was set aside). */
    static final int RESTART = 75;

    public static void main(String[] args) { launch(args); }

    /** Script errors and rejected promises go to the terminal (through alert, which JavaFX forwards). */
    static final String REPORT_ERRORS = """
            window.addEventListener("error", (e) => alert("[tornado-perf] Script error: " + e.message + " at "
              + (e.filename || "") + ":" + (e.lineno || "")));
            window.addEventListener("unhandledrejection", (e) => alert("[tornado-perf] Unhandled: "
              + (e.reason && e.reason.message ? e.reason.message : e.reason)));
            """;

    String option(String name) {
        List<String> raw = getParameters().getRaw();
        int i = raw.indexOf(name);
        return i >= 0 && i + 1 < raw.size() ? raw.get(i + 1) : null;
    }

    boolean has(String name) { return getParameters().getRaw().contains(name); }

    @Override
    public void start(Stage stage) {
        this.stage = stage;
        String settings = option("--settings");
        verbose = has("--verbose");
        Api api = new Api(settings == null ? null : Path.of(settings), new FxDesktop());
        Path web = WebAssets.prepare();
        view = new WebView();
        WebEngine engine = view.getEngine();
        // localStorage (only the theme choice). --webview-data temp: a fresh folder; none: JavaFX's default
        String data = option("--webview-data");
        if (data == null) {
            dataFolder = AppDirs.cache().resolve(DATA_FOLDER);
            engine.setUserDataDirectory(dataFolder.toFile());
        } else if (data.equals("temp")) {
            try {
                engine.setUserDataDirectory(Files.createTempDirectory("tornado-perf-webview-").toFile());
            } catch (IOException e) {
                System.err.println("[tornado-perf] No temporary WebView data folder: " + e);
            }
        } else if (!data.equals("none")) engine.setUserDataDirectory(Path.of(data).toFile());
        if (verbose) System.err.println("[tornado-perf] WebView data folder: " + engine.getUserDataDirectory());
        engine.setOnAlert(e -> System.err.println(e.getData()));  // also script errors, see REPORT_ERRORS
        bridge = new Bridge(engine, api);
        engine.setOnError(e -> {
            System.err.println("[tornado-perf] WebView error: " + e.getEventType() + ": " + e.getMessage()
                    + (e.getException() != null ? " (" + e.getException() + ")" : ""));
            // the data folder (only the theme choice) is locked by another window, or not usable:
            // use a fresh one for this window, so the page still loads
            if (e.getEventType() != javafx.scene.web.WebErrorEvent.ANY) {
                try {
                    java.io.File fresh = java.nio.file.Files.createTempDirectory("tornado-perf-webview-").toFile();
                    fresh.deleteOnExit();
                    engine.setUserDataDirectory(fresh);
                    System.err.println("[tornado-perf] Using " + fresh + " for this window's WebView data.");
                } catch (IOException | RuntimeException ex) {
                    System.err.println("[tornado-perf] No other WebView data folder: " + ex);
                }
            }
        });
        engine.getLoadWorker().exceptionProperty().addListener((obs, old, ex) -> {
            if (ex != null) System.err.println("[tornado-perf] Loading failed: " + ex);
        });
        startWatchdog(engine);
        engine.getLoadWorker().stateProperty().addListener((obs, old, state) -> {
            if (verbose) System.err.println("[tornado-perf] page: " + state + " " + engine.getLocation());
            if (state == Worker.State.SUCCEEDED) {
                loaded = true;
                if (has("--test-page")) {
                    System.err.println("[tornado-perf] Test page loaded: the WebView works.");
                    return;
                }
                JSObject window = (JSObject) engine.executeScript("window");
                window.setMember("javaBridge", bridge);
                engine.executeScript(REPORT_ERRORS);
                long t0 = System.nanoTime();
                try {  // the charts library, not loaded by the page itself (see WebAssets.prepare)
                    engine.executeScript(Files.readString(web.resolve("plotly.min.js")));
                } catch (IOException | RuntimeException ex) {
                    System.err.println("[tornado-perf] Charts library not loaded: " + ex);
                }
                if (verbose) System.err.printf("[tornado-perf] Charts library loaded in %.1f s%n", (System.nanoTime() - t0) / 1e9);
                if (!"function".equals(engine.executeScript("typeof go"))) {
                    System.err.println("[tornado-perf] The UI script (app.js) did not load from " + engine.getLocation()
                            + ": the page stays empty. JavaFX " + System.getProperty("javafx.runtime.version") + ", WebKit "
                            + engine.getUserAgent());
                }
                engine.executeScript(Bridge.SHIM);
                Object nav = engine.executeScript("document.querySelectorAll('#nav button').length");
                System.err.println("[tornado-perf] Page loaded: " + nav + " navigation buttons, " + engine.executeScript(
                        "document.body ? document.body.innerText.length : -1") + " characters of text, window "
                        + (int) view.getWidth() + "x" + (int) view.getHeight());
                afterLoad(engine);
            } else if (state == Worker.State.FAILED) {
                System.err.println("[tornado-perf] The page did not load from " + engine.getLocation() + ": "
                        + engine.getLoadWorker().getException());
            }
        });
        System.err.println("[tornado-perf] UI from " + web + " | JavaFX " + System.getProperty("javafx.runtime.version")
                + " | Java " + System.getProperty("java.version") + " | " + System.getProperty("os.name") + " "
                + System.getProperty("os.arch"));
        if (has("--test-page")) {  // does the WebView work at all here? (no files, no scripts)
            engine.loadContent("<html><body style='font:20px sans-serif;padding:40px'><h1>The WebView works</h1>"
                    + "<p>JavaFX " + System.getProperty("javafx.runtime.version") + " on Java " + System.getProperty("java.version")
                    + "</p></body></html>");
        } else {
            engine.load(web.resolve("index.html").toUri().toString());
        }

        javafx.scene.layout.BorderPane root = new javafx.scene.layout.BorderPane(view);
        root.setTop(Menus.menuBar(Menus.build(new Menus.Actions(api, new FxPage()), System.getProperty("os.name"))));
        Scene scene = new Scene(root, 1400, 900);
        stage.setTitle("TornadoVM Performance Toolkit");
        stage.setMinWidth(900);
        stage.setMinHeight(600);
        try (var in = getClass().getResourceAsStream("/tornado-perf/web/icon.png")) {
            if (in != null) stage.getIcons().add(new Image(in));
        } catch (IOException ignored) {
            // no icon
        }
        stage.setScene(scene);
        stage.show();
    }

    /**
     * When the page has not loaded after 20 s, say where it stopped. A damaged WebView data folder
     * makes WebKit hang on the JavaFX thread itself, so this runs on its own thread: it sets the data
     * folder aside and ends the app (exit code 75; run.sh starts it again, with a fresh folder).
     */
    private void startWatchdog(WebEngine engine) {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(20_000);
            } catch (InterruptedException e) {
                return;
            }
            if (loaded) return;
            System.err.println("[tornado-perf] The page has not loaded after 20 s (the window is not responding).");
            if (dataFolder != null && Files.isDirectory(dataFolder)) {
                Path aside = dataFolder.resolveSibling(DATA_FOLDER + "-damaged-" + System.currentTimeMillis());
                try {
                    Files.move(dataFolder, aside);
                    System.err.println("[tornado-perf] The WebView data folder may be damaged (it only holds the theme choice): "
                            + "moved to " + aside + ". Starting again with a fresh one.");
                    Runtime.getRuntime().halt(RESTART);
                } catch (IOException e) {
                    System.err.println("[tornado-perf] Could not move " + dataFolder + " aside: " + e + ". Close the app, delete "
                            + "that folder and start it again.");
                }
            } else {
                System.err.println("[tornado-perf] Close the app and start it with --verbose; a thread dump (jcmd <pid> Thread.print) shows where it hangs.");
            }
        }, "page-watchdog");
        t.setDaemon(true);
        t.start();
    }

    private void afterLoad(WebEngine engine) {
        String theme = option("--theme");
        if (theme != null) engine.executeScript("setTheme(" + quote("dark".equals(theme) ? "dark" : "light") + ")");
        if (has("--self-test")) {
            engine.executeScript("window.__selftest = null; window.pywebview.api.list_sessions().then("
                    + "r => window.__selftest = JSON.stringify({sessions: (r.sessions || []).length, error: r.error || null}))");
            poll(engine, 0);
        } else if (option("--screenshot") != null) {
            String target = option("--view"), script = option("--eval");
            Timeline t = new Timeline(new KeyFrame(Duration.seconds(3), e -> {
                if (script != null) engine.executeScript(script);
                else if (target != null) engine.executeScript("go(" + quote(target) + ")");
            }), new KeyFrame(Duration.seconds(6), e -> {
                save(view.snapshot(null, null), Path.of(option("--screenshot")));
                Platform.exit();
            }));
            t.play();
        }
    }

    private void poll(WebEngine engine, int tries) {
        Timeline t = new Timeline(new KeyFrame(Duration.millis(250), e -> {
            Object result = engine.executeScript("window.__selftest");
            Object nav = engine.executeScript("document.querySelectorAll('#nav button').length");
            if (result instanceof String s) {
                System.out.println("{\"ok\": " + (!s.contains("\"error\":\"") && ((Number) nav).intValue() > 0)
                        + ", \"page\": {\"nav_buttons\": " + nav + "}, \"bridge\": " + s + "}");
                Platform.exit();
            } else if (tries > 80) {
                System.out.println("{\"ok\": false, \"error\": \"the bridge did not answer\"}");
                Platform.exit();
            } else {
                poll(engine, tries + 1);
            }
        }));
        t.play();
    }

    static String quote(String s) { return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""; }

    static void save(WritableImage img, Path file) {
        int w = (int) img.getWidth(), h = (int) img.getHeight();
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        PixelReader r = img.getPixelReader();
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) out.setRGB(x, y, r.getArgb(x, y));
        try {
            javax.imageio.ImageIO.write(out, "png", file.toFile());
        } catch (IOException e) {
            System.err.println("Cannot save " + file + ": " + e.getMessage());
        }
    }

    @Override
    public void stop() {
        if (bridge != null) bridge.shutdown();
    }

    /** The page as the menu actions see it: scripts run on the JavaFX thread, the caller waits for the value. */
    final class FxPage implements Menus.Page {
        @Override
        public Object js(String code) {
            if (Platform.isFxApplicationThread()) return view.getEngine().executeScript(code);
            CompletableFuture<Object> result = new CompletableFuture<>();
            Platform.runLater(() -> {
                try {
                    result.complete(view.getEngine().executeScript(code));
                } catch (RuntimeException e) {
                    result.completeExceptionally(e);
                }
            });
            try {
                return result.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (ExecutionException e) {
                throw new IllegalStateException(e.getCause());
            }
        }

        @Override
        public void quit() { Platform.runLater(Platform::exit); }

        @Override
        public void openUrl(String url) { getHostServices().showDocument(url); }
    }

    /** Native file dialogs (on the JavaFX thread) and opening files with the OS. */
    final class FxDesktop implements Api.Desktop {
        @Override
        public String choosePath(String kind, String title) {
            CompletableFuture<String> result = new CompletableFuture<>();
            Platform.runLater(() -> {
                try {
                    File f;
                    if ("folder".equals(kind)) {
                        DirectoryChooser d = new DirectoryChooser();
                        d.setTitle(title.isEmpty() ? "Choose a folder" : title);
                        f = d.showDialog(stage);
                    } else {
                        FileChooser c = new FileChooser();
                        c.setTitle(title.isEmpty() ? "Choose a file" : title);
                        f = "save".equals(kind) ? c.showSaveDialog(stage) : c.showOpenDialog(stage);
                    }
                    result.complete(f == null ? "" : f.getAbsolutePath());
                } catch (RuntimeException e) {
                    result.completeExceptionally(e);
                }
            });
            try {
                return result.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "";
            } catch (ExecutionException e) {
                throw new IllegalStateException(e.getCause());
            }
        }

        @Override
        public void open(Path path) {
            if (!Files.exists(path)) throw new IllegalArgumentException(path + " does not exist.");
            getHostServices().showDocument(path.toUri().toString());
        }
    }
}
