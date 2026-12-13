// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import uk.ac.manchester.tornado.perf.core.Json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The menu bar: structure and what the actions do, with a stand-in page. */
class MenusTest {
    @TempDir
    Path tmp;

    static final class FakePage implements Menus.Page {
        final List<String> calls = new ArrayList<>(), opened = new ArrayList<>();
        String view = "sessions", session = "";
        boolean quit;

        @Override
        public Object js(String code) {
            calls.add(code);
            return code.startsWith("(state.view") ? (view.equals("sessions") ? session : "") : null;
        }

        @Override
        public void quit() { quit = true; }

        @Override
        public void openUrl(String url) { opened.add(url); }
    }

    static final class FakeDesktop implements Api.Desktop {
        String path = "";
        final List<Path> opened = new ArrayList<>();

        @Override
        public String choosePath(String kind, String title) { return path; }

        @Override
        public void open(Path p) { opened.add(p); }
    }

    record Setup(Api api, FakePage page, FakeDesktop desktop, Menus.Actions actions) {
    }

    Setup setup() throws Exception {
        Path settings = tmp.resolve("settings.json");
        Files.writeString(settings, "{\"sessions_dir\": " + Json.compact(tmp.resolve("sessions").toString()) + "}");
        FakeDesktop desktop = new FakeDesktop();
        Api api = new Api(settings, desktop);
        FakePage page = new FakePage();
        return new Setup(api, page, desktop, new Menus.Actions(api, page));
    }

    static List<String> titles(List<Menus.Item> items) {
        return items.stream().map(Menus.Item::title).toList();
    }

    @Test
    void menuStructure() throws Exception {
        Setup s = setup();
        List<Menus.Item> menus = Menus.build(s.actions, "Linux");
        assertEquals(List.of("File", "View", "Help"), titles(menus));
        assertEquals(List.of("File", "Go", "Help"), titles(Menus.build(s.actions, "Mac OS X")));
        assertEquals(List.of("File", "View", "Help"), titles(Menus.build(s.actions, "Windows 11")));
        assertTrue(titles(menus.get(0).children()).containsAll(List.of("Open recording…", "Export session…", "Quit")));
        assertTrue(titles(menus.get(1).children()).containsAll(List.of("1 · Java profiling", "2 · TornadoVM profiling", "Theme", "Reload")));
    }

    @Test
    void fileActions() throws Exception {
        Setup s = setup();
        String sample = ApiTest.call(s.api, "examples").get("profile").asText();
        s.desktop.path = sample;
        s.actions.openRecording();
        String last = s.page.calls.get(s.page.calls.size() - 1);
        assertTrue(last.startsWith("go(\"sessions\", \"") && last.endsWith("\")"), last);
        String id = last.substring("go(\"sessions\", \"".length(), last.length() - 2);
        assertEquals(1, ApiTest.call(s.api, "list_sessions").get("sessions").size());

        s.page.session = id;
        s.desktop.path = tmp.resolve("out.zip").toString();
        s.actions.exportSession();
        last = s.page.calls.get(s.page.calls.size() - 1);
        assertTrue(last.startsWith("toast(\"Exported to ") && last.endsWith("\"info\")"), last);
        assertTrue(Files.size(tmp.resolve("out.zip")) > 0);

        s.desktop.path = tmp.resolve("report.html").toString();
        s.actions.saveReport();
        assertTrue(s.page.calls.get(s.page.calls.size() - 1).startsWith("toast(\"Report saved to "));
        assertTrue(Files.readString(tmp.resolve("report.html")).contains("<html"));

        s.actions.openSessionsFolder();
        assertEquals(tmp.resolve("sessions"), s.desktop.opened.get(0));

        s.desktop.path = "";  // the dialog was cancelled: nothing happens
        int before = s.page.calls.size();
        s.actions.openRecording();
        assertEquals(before, s.page.calls.size());

        s.desktop.path = tmp.resolve("nothing.txt").toString();
        Files.writeString(tmp.resolve("nothing.txt"), "hello");
        s.actions.openRecording();
        last = s.page.calls.get(s.page.calls.size() - 1);
        assertTrue(last.startsWith("toast(\"Could not open ") && last.endsWith("\"error\")"), last);

        s.actions.quit();
        assertTrue(s.page.quit);
    }

    @Test
    void sessionActionsNeedAnOpenSession() throws Exception {
        Setup s = setup();
        s.page.view = "home";
        s.desktop.path = tmp.resolve("out.zip").toString();
        s.actions.exportSession();
        assertTrue(!Files.exists(tmp.resolve("out.zip")));
        assertTrue(s.page.calls.get(s.page.calls.size() - 1).contains("Open a session first"));
    }

    @Test
    void viewAndHelp() throws Exception {
        Setup s = setup();
        s.actions.go("java");
        s.actions.theme("dark");
        assertEquals(List.of("go(\"java\")", "setTheme(\"dark\")"), s.page.calls);
        List<Menus.Item> menus = Menus.build(s.actions, "Linux");
        menus.get(1).children().get(0).action().run();
        assertEquals("go(\"home\")", s.page.calls.get(2));
        menus.get(2).children().get(0).action().run();
        assertTrue(s.page.opened.get(0).endsWith("docs/USER_GUIDE.md"));
        menus.get(2).children().get(menus.get(2).children().size() - 1).action().run();
        assertTrue(s.page.calls.get(3).startsWith("toast(\"TornadoVM Performance Toolkit " + uk.ac.manchester.tornado.perf.core.Version.TOOLKIT + " \\u00b7 Apache-2.0"), s.page.calls.get(3));
    }

    /** The page draws the menus from the bridge method "menus" and runs an item with "menu_action". */
    @Test
    void theBridgeDescribesAndRunsTheMenus() throws Exception {
        Setup s = setup();
        Menus.register(s.api(), Menus.build(s.actions(), "Linux"));
        com.fasterxml.jackson.databind.JsonNode menus = s.api().invoke("menus", Json.array()).get("menus");
        assertEquals(List.of("File", "View", "Help"), List.of(menus.get(0).get("title").asText(), menus.get(1).get("title").asText(),
                menus.get(2).get("title").asText()));
        com.fasterxml.jackson.databind.JsonNode help = menus.get(2).get("items");
        com.fasterxml.jackson.databind.JsonNode about = help.get(help.size() - 1);
        assertEquals("About", about.get("title").asText());
        assertTrue(menus.get(0).get("items").get(2).get("separator").asBoolean());
        assertTrue(menus.get(1).get("items").findValues("items").size() > 0, "the Theme sub-menu");
        assertTrue(s.api().invoke("menu_action", Json.array().add(about.get("id").asText())).path("ok").asBoolean());
        for (int i = 0; i < 100 && s.page().calls.isEmpty(); i++) Thread.sleep(20);  // the menu worker runs it
        assertTrue(s.page().calls.get(0).startsWith("toast(\"TornadoVM Performance Toolkit"), s.page().calls.toString());
        assertTrue(s.api().invoke("menu_action", Json.array().add("9.9")).path("error").asText().contains("No menu item"));
    }
}
