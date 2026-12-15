// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

import com.sun.jna.Callback;
import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import uk.ac.manchester.tornado.perf.core.WebViewSupport;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * The window: the operating system's own web view (WebKitGTK on Linux, WKWebView on macOS, Edge WebView2 on Windows)
 * through the webview library (https://github.com/webview/webview, MIT), called with JNA. Nothing of it is a
 * server: the page is a local file and talks to Java through bound functions.
 *
 * <p>Threads: the window is created and runs on the thread that calls {@link #run()} (on macOS the process's first
 * thread: start Java with {@code -XstartOnFirstThread}). Other threads use {@link #dispatch(Runnable)}, which runs on
 * the window's thread; {@link #eval(String)} and {@link #evalForResult(String)} do this for them.
 */
final class Webview implements AutoCloseable {
    /** The C API of webview 0.12 (webview.h). */
    interface Lib extends Library {
        Pointer webview_create(int debug, Pointer window);

        int webview_destroy(Pointer w);

        int webview_run(Pointer w);

        int webview_terminate(Pointer w);

        int webview_dispatch(Pointer w, DispatchFn fn, Pointer arg);

        int webview_set_title(Pointer w, String title);

        int webview_set_size(Pointer w, int width, int height, int hints);

        int webview_navigate(Pointer w, String url);

        int webview_set_html(Pointer w, String html);

        int webview_init(Pointer w, String js);

        int webview_eval(Pointer w, String js);

        int webview_bind(Pointer w, String name, BindFn fn, Pointer arg);

        int webview_return(Pointer w, String id, int status, String result);
    }

    interface DispatchFn extends Callback {
        void invoke(Pointer w, Pointer arg);
    }

    interface BindFn extends Callback {
        void invoke(Pointer id, Pointer request, Pointer arg);  // UTF-8 C strings (read with utf8)
    }

    static String utf8(Pointer p) { return p == null ? null : p.getString(0, "UTF-8"); }

    static final int HINT_NONE = 0, HINT_MIN = 1;

    /** Where the native library is looked for, first match wins. */
    static List<Path> candidates() {
        List<Path> out = new ArrayList<>();
        String explicit = System.getProperty("tornado.perf.webview");
        if (explicit != null && !explicit.isBlank()) out.add(Path.of(explicit));
        String name = System.mapLibraryName("webview");
        List<String> dirs = new ArrayList<>(List.of(Platform.RESOURCE_PREFIX));
        if (Platform.isMac()) dirs.add("darwin");  // one universal library for both architectures
        try {  // next to the jars of a package (lib/native/<platform>/), or in the source tree (java/webview/target/native)
            Path jar = Path.of(Webview.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Path lib = Files.isDirectory(jar) ? jar : jar.getParent();
            for (String d : dirs) {
                out.add(lib.resolve("native").resolve(d).resolve(name));
                out.add(lib.resolve("../../../webview/target/native").resolve(d).resolve(name).normalize());  // app/target/classes
                out.add(lib.resolve("../../webview/target/native").resolve(d).resolve(name).normalize());     // app/target/*.jar
            }
        } catch (Exception ignored) {
            uk.ac.manchester.tornado.perf.core.Log.swallowed(ignored);
            // no code source: only the system's library below
        }
        return out;
    }

    /**
     * The webview library, loaded. Throws IllegalStateException with a message for people (what is missing, how to install
     * it on this system, why it is needed) when the system's web engine or the library is missing.
     */
    /**
     * webview takes and gives UTF-8; JNA's default is the platform's encoding, which on Windows is a code page (cp1252):
     * a '·' in a result then reaches the page as invalid UTF-8, and the call is never answered.
     */
    static final java.util.Map<String, Object> UTF8 = java.util.Map.of(Library.OPTION_STRING_ENCODING, "UTF-8");

    static Lib load() {
        // the check explains a failure; it does not stop a load that works (an engine in a place it does not know)
        for (Path p : candidates()) {
            if (!Files.isRegularFile(p)) continue;
            try {
                return Native.load(p.toAbsolutePath().toString(), Lib.class, UTF8);
            } catch (UnsatisfiedLinkError e) {  // found, but what it links to is missing (the system's web engine)
                WebViewSupport.Status status = WebViewSupport.check();
                throw new IllegalStateException(status.installed() ? cannotLoad(p.toString(), e, status) : status.message(), e);
            }
        }
        try {  // a webview library installed on the system (e.g. a distribution package)
            return Native.load("webview", Lib.class, UTF8);
        } catch (UnsatisfiedLinkError e) {
            WebViewSupport.Status status = WebViewSupport.check();
            throw new IllegalStateException(status.problem().isEmpty() ? cannotLoad(System.mapLibraryName("webview"), e, status) : status.message(), e);
        }
    }

    static String cannotLoad(String library, UnsatisfiedLinkError e, WebViewSupport.Status status) {
        List<String> steps = WebViewSupport.installSteps(uk.ac.manchester.tornado.perf.core.Command.os(), "");
        StringBuilder sb = new StringBuilder("The desktop window's library " + library + " could not be loaded: " + e.getMessage()
                + "\nThis usually means the system's web engine (" + status.engine() + ") is missing or of another version.");
        if (!steps.isEmpty()) {
            sb.append("\n\nTo install it:");
            steps.forEach(st -> sb.append("\n  ").append(st));
        }
        return sb.append("\n\nWhy: ").append(WebViewSupport.WHY).toString();
    }

    /** Why webview_create gave no window. */
    static String noWindow() {
        String os = uk.ac.manchester.tornado.perf.core.Command.os();
        if (os.equals("linux") && System.getenv("DISPLAY") == null && System.getenv("WAYLAND_DISPLAY") == null) {
            return "The desktop window needs a display, and there is none here (no DISPLAY or WAYLAND_DISPLAY: an SSH session or a server?). "
                    + "Use the command line (tornado-perf), or start the window on a desktop (on a server: xvfb-run for tests).";
        }
        WebViewSupport.Status s = WebViewSupport.check();
        return "The web view could not be created. " + (s.problem().isEmpty() ? "Check that " + s.engine() + " works on this system." : "")
                + "\n\n" + s.message();
    }

    final Lib lib;
    final Pointer w;
    final Thread owner;
    /** Callbacks are kept here: JNA must not let a callback that native code still holds be collected. */
    private final List<Object> keep = new ArrayList<>();
    private final Map<Long, Runnable> pending = new ConcurrentHashMap<>();
    private final Map<Long, Consumer<String>> answers = new ConcurrentHashMap<>();
    private final AtomicLong ids = new AtomicLong();
    private final DispatchFn dispatcher;

    Webview(boolean debug) {
        lib = load();
        owner = Thread.currentThread();
        w = lib.webview_create(debug ? 1 : 0, null);
        if (w == null) throw new IllegalStateException(noWindow());
        dispatcher = (win, arg) -> {
            Runnable r = pending.remove(Pointer.nativeValue(arg));
            if (r != null) r.run();
        };
        keep.add(dispatcher);
        // evalForResult's answers come back through this function
        bind("__tpkAnswer", (id, request) -> {
            String[] args = Bridge.args(request);
            Consumer<String> c = answers.remove(Long.parseLong(args[0]));
            if (c != null) c.accept(args.length > 1 ? args[1] : null);
            return "null";
        });
    }

    void title(String title) { lib.webview_set_title(w, title); }

    void size(int width, int height, int hints) { lib.webview_set_size(w, width, height, hints); }

    void navigate(String url) { lib.webview_navigate(w, url); }

    void html(String html) { lib.webview_set_html(w, html); }

    /** A script that runs in every page before its own scripts. */
    void init(String js) { lib.webview_init(w, js); }

    /** A JavaScript function of the page, answered by Java: {@code handler(callId, requestJson)} returns JSON. */
    interface Handler {
        String handle(String id, String request);
    }

    /** {@code window.name(...)}: the handler runs on the window's thread; its JSON result resolves the page's Promise. */
    void bind(String name, Handler h) {
        BindFn fn = (idPtr, requestPtr, arg) -> {
            String id = utf8(idPtr), request = utf8(requestPtr);
            String result;
            int status = 0;
            try {
                result = h.handle(id, request);
            } catch (RuntimeException e) {
                status = 1;
                result = Bridge.quote(String.valueOf(e.getMessage()));
            }
            if (result != null) lib.webview_return(w, id, status, result);  // null: answered later with answer()
        };
        keep.add(fn);
        lib.webview_bind(w, name, fn, null);
    }

    /** Resolves (status 0) or rejects a bound call answered later; from any thread. */
    void answer(String id, int status, String json) { dispatch(() -> lib.webview_return(w, id, status, json)); }

    /** Runs on the window's thread (directly when already there). */
    void dispatch(Runnable r) {
        if (Thread.currentThread() == owner) {
            r.run();
            return;
        }
        long id = ids.incrementAndGet();
        pending.put(id, r);
        lib.webview_dispatch(w, dispatcher, new Pointer(id));
    }

    /** Runs a script in the page; from any thread. */
    void eval(String js) { dispatch(() -> lib.webview_eval(w, js)); }

    /**
     * Runs a script in the page and waits for its value (as text; null for null or undefined). Not on the window's
     * thread: the answer comes through that thread.
     */
    String evalForResult(String expression) {
        if (Thread.currentThread() == owner) throw new IllegalStateException("evalForResult on the window's thread would wait forever");
        long id = ids.incrementAndGet();
        java.util.concurrent.CompletableFuture<String> f = new java.util.concurrent.CompletableFuture<>();
        answers.put(id, f::complete);
        eval("Promise.resolve().then(() => (" + expression + ")).then(v => window.__tpkAnswer(" + id + ", v == null ? null : String(v)),"
                + " e => window.__tpkAnswer(" + id + ", null))");
        try {
            return f.get(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            answers.remove(id);
            return null;
        }
    }

    /** Shows the window until it is closed or {@link #terminate()} is called; on the thread that created it. */
    void run() { lib.webview_run(w); }

    /** Closes the window; from any thread. */
    void terminate() { dispatch(() -> lib.webview_terminate(w)); }

    @Override
    public void close() { lib.webview_destroy(w); }
}
