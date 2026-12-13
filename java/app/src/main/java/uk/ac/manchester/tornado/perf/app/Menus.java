// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

import uk.ac.manchester.tornado.perf.core.PyJson;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import uk.ac.manchester.tornado.perf.core.Json;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The menu bar: File, View (Go on macOS), Help. The page draws it (app.js, from {@link #describe}) and runs an item
 * through the bridge ({@code menu_action}); the actions reuse the bridge API and steer the page through its own
 * functions (go, toast, setTheme).
 */
final class Menus {
    static final String DOCS = "https://github.com/beehive-lab/tornadovm-perf-toolkit/blob/main/docs/";
    static final String ISSUES = "https://github.com/beehive-lab/tornadovm-perf-toolkit/issues";

    /** The pages, in the order of the navigation; null is a separator. */
    static final List<String[]> VIEWS = Arrays.asList(new String[]{"Home", "home"}, new String[]{"1 · Java profiling", "java"},
            new String[]{"2 · TornadoVM profiling", "tornado"}, null, new String[]{"Sessions", "sessions"},
            new String[]{"Compare", "compare"}, new String[]{"Sweeps", "sweeps"}, null, new String[]{"TornadoPulse", "pulse"},
            new String[]{"TornadoViz", "viz"}, null, new String[]{"System", "system"}, new String[]{"Settings", "settings"});

    /** The window, as the actions see it (a stand-in in tests). */
    interface Page {
        /** Runs a script in the page and returns its value. */
        Object js(String code);

        void quit();

        void openUrl(String url);
    }

    /** A menu entry: an action, a sub-menu (children) or a separator (no title). */
    record Item(String title, Runnable action, List<Item> children) {
        static Item action(String title, Runnable action) { return new Item(title, action, null); }

        static Item menu(String title, List<Item> children) { return new Item(title, null, children); }

        static final Item SEPARATOR = new Item(null, null, null);
    }

    /** What the menu items do. */
    static final class Actions {
        final Api api;
        final Page page;

        Actions(Api api, Page page) {
            this.api = api;
            this.page = page;
        }

        static String js(String s) { return PyJson.pyJson(TextNode.valueOf(s), -1); }

        JsonNode call(String method, Object... args) {
            return api.invoke(method, Json.MAPPER.valueToTree(List.of(args)));
        }

        void go(String view) { page.js("go(" + js(view) + ")"); }

        void go(String view, String arg) { page.js("go(" + js(view) + ", " + js(arg) + ")"); }

        void toast(String message, String kind) { page.js("toast(" + js(message) + ", " + js(kind) + ")"); }

        String currentSession() {
            Object sid = page.js("(state.view === 'sessions' && state.selectedSession) || ''");
            String s = sid == null ? "" : sid.toString();
            if (s.isEmpty()) toast("Open a session first (Results → Sessions), then use this again.", "info");
            return s;
        }

        // -- File --------------------------------------------------------------------------------
        void openRecording() {
            String path = call("choose_path", "file", "Open a recording").path("path").asText("");
            if (path.isEmpty()) return;
            JsonNode result = call("import_into_session", path);
            if (result.has("error")) toast("Could not open " + path + ": " + result.get("error").asText(), "error");
            else go("sessions", result.get("session").asText());
        }

        void importIntoSession() {
            String sid = currentSession();
            if (sid.isEmpty()) return;
            String path = call("choose_path", "file", "Add a file to this session").path("path").asText("");
            if (path.isEmpty()) return;
            JsonNode result = call("import_into_session", path, "", sid);
            if (result.has("error")) toast(result.get("error").asText(), "error");
            else go("sessions", sid);
        }

        void exportSession() {
            String sid = currentSession();
            if (sid.isEmpty()) return;
            String dest = call("choose_path", "save", "Export the session (zip)").path("path").asText("");
            if (dest.isEmpty()) return;
            JsonNode result = call("export_session", sid, dest);
            List<String> notes = result.has("notes") && result.get("notes").isArray() ? Json.strings(result.get("notes")) : List.of();
            String note = String.join(" ", notes);
            toast(result.has("error") ? result.get("error").asText()
                            : "Exported to " + result.path("path").asText(dest) + (note.isEmpty() ? "" : ". " + note),
                    result.has("error") ? "error" : "info");
        }

        void saveReport() {
            String sid = currentSession();
            if (sid.isEmpty()) return;
            String dest = call("choose_path", "save", "Save an HTML report").path("path").asText("");
            if (dest.isEmpty()) return;
            JsonNode result = call("save_report", sid, dest);
            toast(result.has("error") ? result.get("error").asText() : "Report saved to " + result.path("path").asText(dest),
                    result.has("error") ? "error" : "info");
        }

        void openSessionsFolder() { call("open_path", api.store().root().toString()); }

        void quit() { page.quit(); }

        // -- View / Help -------------------------------------------------------------------------
        void theme(String choice) { page.js("setTheme(" + js(choice) + ")"); }

        void reload() { page.js("location.reload()"); }

        void about() {
            toast("TornadoVM Performance Toolkit " + WebAssets.VERSION + " · Apache-2.0 · runs locally, no server", "info");
        }
    }

    static boolean isMac(String os) { return os.toLowerCase(Locale.ROOT).startsWith("mac"); }

    static List<Item> build(Actions a, String os) {
        List<Item> views = new ArrayList<>();
        for (String[] v : VIEWS) views.add(v == null ? Item.SEPARATOR : Item.action(v[0], () -> a.go(v[1])));
        views.add(Item.SEPARATOR);
        views.add(Item.menu("Theme", List.of(Item.action("Auto – follow the system", () -> a.theme("auto")),
                Item.action("Light", () -> a.theme("light")), Item.action("Dark", () -> a.theme("dark")))));
        views.add(Item.action("Reload", a::reload));
        return List.of(
                Item.menu("File", List.of(
                        Item.action("Open recording…", a::openRecording),
                        Item.action("Add file to this session…", a::importIntoSession),
                        Item.SEPARATOR,
                        Item.action("Export session…", a::exportSession),
                        Item.action("Save HTML report…", a::saveReport),
                        Item.SEPARATOR,
                        Item.action("Open sessions folder", a::openSessionsFolder),
                        Item.SEPARATOR,
                        Item.action("Quit", a::quit))),
                // macOS: the pages go in "Go" (as in Finder)
                Item.menu(isMac(os) ? "Go" : "View", views),
                Item.menu("Help", List.of(
                        Item.action("User guide", () -> a.page.openUrl(DOCS + "USER_GUIDE.md")),
                        Item.action("Getting started", () -> a.page.openUrl(DOCS + "USER_GUIDE.md#getting-started")),
                        Item.action("Command line – tornado-perf", () -> a.page.openUrl(DOCS + "CLI_CONTRACT.md")),
                        Item.SEPARATOR,
                        Item.action("Report an issue", () -> a.page.openUrl(ISSUES)),
                        Item.action("About", a::about))));
    }

    /** One worker for the menu actions: they open dialogs and call the bridge, which waits for the page. */
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "menu-actions");
        t.setDaemon(true);
        return t;
    });

    /** The menus as the page draws them: {@code [{title, items: [{id, title} | {separator: true} | {title, items}]}]}. */
    static ArrayNode describe(List<Item> menus, Map<String, Runnable> actions) {
        ArrayNode out = Json.array();
        for (Item m : menus) out.add(describe(m, actions, String.valueOf(out.size())));
        return out;
    }

    private static ObjectNode describe(Item item, Map<String, Runnable> actions, String id) {
        ObjectNode o = Json.object();
        if (item.title() == null) return o.put("separator", true);
        o.put("title", item.title());
        if (item.children() != null) {
            ArrayNode items = o.putArray("items");
            for (Item c : item.children()) items.add(describe(c, actions, id + "." + items.size()));
        } else {
            o.put("id", id);
            actions.put(id, item.action());
        }
        return o;
    }

    /** The menu bar's two bridge methods: {@code menus} and {@code menu_action(id)} (which runs on the menu worker). */
    static void register(Api api, List<Item> menus) {
        Map<String, Runnable> actions = new LinkedHashMap<>();
        ArrayNode described = describe(menus, actions);
        api.method("menus", a -> {
            ObjectNode o = Json.object();
            o.set("menus", described);
            return o;
        });
        api.method("menu_action", a -> {
            String id = a.path(0).asText();
            Runnable r = actions.get(id);
            if (r == null) throw new IllegalArgumentException("No menu item " + id + ".");
            WORKER.submit(() -> {
                try {
                    r.run();
                } catch (RuntimeException ex) {
                    System.err.println("[tornado-perf] Menu " + id + ": " + ex);
                }
            });
            return Api.ok();
        });
    }
}
