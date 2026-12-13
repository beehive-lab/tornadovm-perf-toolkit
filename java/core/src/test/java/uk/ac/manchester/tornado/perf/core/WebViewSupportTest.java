// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the toolkit says when the desktop window's web engine is missing, per system. */
class WebViewSupportTest {
    @Test
    void installStepsForEachLinuxFamily() {
        assertTrue(WebViewSupport.installSteps("linux", "ubuntu debian").get(0).startsWith("sudo apt install libwebkit2gtk-4.1-0"));
        assertTrue(WebViewSupport.installSteps("linux", "debian").get(0).startsWith("sudo apt install"));
        assertTrue(WebViewSupport.installSteps("linux", "rocky rhel centos fedora").get(0).startsWith("sudo dnf install webkit2gtk4.1"));
        assertTrue(WebViewSupport.installSteps("linux", "opensuse-tumbleweed opensuse suse").get(0).startsWith("sudo zypper install"));
        assertTrue(WebViewSupport.installSteps("linux", "manjaro arch").get(0).startsWith("sudo pacman -S webkit2gtk-4.1"));
        assertEquals(4, WebViewSupport.installSteps("linux", "").size(), "unknown distribution: every command");
        assertEquals(List.of(), WebViewSupport.installSteps("macos", ""), "part of macOS");
        assertTrue(String.join(" ", WebViewSupport.installSteps("windows", "")).contains(WebViewSupport.WEBVIEW2_URL));
    }

    @Test
    void theMessageSaysWhatHowAndWhy() {
        WebViewSupport.Status missing = new WebViewSupport.Status(false, "WebKitGTK 4.1", false, "", "The desktop window needs WebKitGTK 4.1, "
                + "which is not installed on this system.", WebViewSupport.installSteps("linux", "ubuntu"));
        String m = missing.message();
        assertTrue(m.startsWith("The desktop window needs WebKitGTK 4.1"), m);
        assertTrue(m.contains("To install it:\n  sudo apt install libwebkit2gtk-4.1-0"), m);
        assertTrue(m.contains("Why: ") && m.contains("does not ship a browser engine"), m);
        JsonNode j = missing.toJson();
        for (String f : List.of("ready", "engine", "engine_installed", "library", "problem", "install", "why")) assertTrue(j.has(f), f);
    }

    @Test
    void thisMachineGivesAnAnswer() {
        WebViewSupport.Status s = WebViewSupport.check();
        assertEquals(s.problem().isEmpty(), s.ready());
        assertEquals(s.installed(), s.install().isEmpty());
    }
}
