// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Can the desktop window run here? It draws the toolkit's pages with the operating system's own web engine (WebKitGTK
 * on Linux, WebKit on macOS, Edge WebView2 on Windows) through the small webview library in the packages
 * (lib/native). This checks both without opening a window, says why the engine is needed, and how to install it on
 * this system. The command line does not need either; `tornado-perf system` reports this as "window".
 */
public final class WebViewSupport {
    private WebViewSupport() {}

    public static final String WHY = "The desktop window shows the toolkit's pages with the web engine that is part of the operating system "
            + "(WebKitGTK on Linux, WebKit on macOS, Edge WebView2 on Windows). The toolkit does not ship a browser engine of its own: that "
            + "keeps the download small (about 7 MB instead of 85 to 250 MB) and everything it ships permissively licensed. The command line "
            + "(tornado-perf) and the agent API do not need it.";

    /** The Edge WebView2 runtime's id in the registry and its download page. */
    static final String WEBVIEW2_KEY = "{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}";
    public static final String WEBVIEW2_URL = "https://developer.microsoft.com/microsoft-edge/webview2/";
    static final String WEBKITGTK = "libwebkit2gtk-4.1.so.0";

    /**
     * @param ready     the window can start (as far as can be known without opening it)
     * @param engine    the system web engine's name
     * @param installed the system web engine was found
     * @param library   the webview library's path, or "" when not found
     * @param problem   what is missing, for people; "" when ready
     * @param install   how to install the engine on this system (commands or steps); empty when nothing is needed
     */
    public record Status(boolean ready, String engine, boolean installed, String library, String problem, List<String> install) {
        public ObjectNode toJson() {
            ObjectNode o = Json.object();
            o.put("ready", ready).put("engine", engine).put("engine_installed", installed).put("library", library).put("problem", problem);
            o.set("install", Json.toArray(install));
            o.put("why", WHY);
            return o;
        }

        /** The whole explanation: what is missing, how to install it, why it is needed. */
        public String message() {
            StringBuilder sb = new StringBuilder(problem.isEmpty() ? "The desktop window can run." : problem);
            if (!install.isEmpty()) {
                sb.append("\n\nTo install it:");
                for (String s : install) sb.append("\n  ").append(s);
            }
            sb.append("\n\nWhy: ").append(WHY);
            return sb.toString();
        }
    }

    public static Status check() {
        String os = Command.os();
        String engine = engineName(os);
        boolean installed = engineInstalled(os);
        Optional<Path> lib = library();
        List<String> install = installed ? List.of() : installSteps(os, linuxDistribution());
        String problem = "";
        if (!installed) problem = "The desktop window needs " + engine + ", which is not installed on this system.";
        else if (lib.isEmpty()) problem = "The desktop window's library (" + libraryName(os) + ") is missing from this installation: use a release "
                + "package, or build it in the source tree with java/webview/build.sh.";
        return new Status(problem.isEmpty(), engine, installed, lib.map(Path::toString).orElse(""), problem, install);
    }

    static String engineName(String os) {
        return switch (os) {
            case "windows" -> "the Microsoft Edge WebView2 Runtime";
            case "macos" -> "WebKit (part of macOS)";
            default -> "WebKitGTK 4.1";
        };
    }

    static String libraryName(String os) {
        return switch (os) {
            case "windows" -> "webview.dll";
            case "macos" -> "libwebview.dylib";
            default -> "libwebview.so";
        };
    }

    /** The folder of lib/native that holds this system's library (the names java/webview/build.sh uses). */
    static List<String> platformDirs(String os) {
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        boolean arm = arch.equals("aarch64") || arch.equals("arm64");
        return switch (os) {
            case "windows" -> List.of(arm ? "win32-aarch64" : "win32-x86-64");
            case "macos" -> List.of("darwin", arm ? "darwin-aarch64" : "darwin-x86-64");
            default -> List.of(arm ? "linux-aarch64" : "linux-x86-64");
        };
    }

    /** The webview library next to the jars (lib/native/PLATFORM) or in the source tree (java/webview/target/native). */
    public static Optional<Path> library() {
        String explicit = System.getProperty("tornado.perf.webview");
        if (explicit != null && !explicit.isBlank()) return Optional.of(Path.of(explicit)).filter(Files::isRegularFile);
        String os = Command.os();
        String name = libraryName(os);
        List<Path> roots = new ArrayList<>();
        try {
            Path jar = Path.of(WebViewSupport.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Path dir = Files.isDirectory(jar) ? jar : jar.getParent();  // lib/ of a package, or core/target/classes
            roots.add(dir.resolve("native"));
            roots.add(dir.resolve("../../../webview/target/native").normalize());  // core/target/classes
            roots.add(dir.resolve("../../webview/target/native").normalize());     // core/target/*.jar
        } catch (Exception e) {
            Log.swallowed(e);
        }
        for (Path root : roots) {
            for (String d : platformDirs(os)) {
                Path p = root.resolve(d).resolve(name);
                if (Files.isRegularFile(p)) return Optional.of(p);
            }
        }
        return Optional.empty();
    }

    static boolean engineInstalled(String os) {
        return switch (os) {
            case "macos" -> true;  // WKWebView is part of macOS
            case "windows" -> webView2Installed();
            default -> webKitGtkInstalled();
        };
    }

    /** WebKitGTK 4.1 in the system's library folders, or known to the dynamic linker. */
    static boolean webKitGtkInstalled() {
        for (String dir : List.of("/usr/lib", "/usr/lib64", "/usr/lib/x86_64-linux-gnu", "/usr/lib/aarch64-linux-gnu", "/lib",
                "/lib64", "/lib/x86_64-linux-gnu", "/lib/aarch64-linux-gnu", "/usr/local/lib")) {
            if (Files.exists(Path.of(dir, WEBKITGTK))) return true;
        }
        Command.Result r = Command.run(List.of("ldconfig", "-p"));
        if (!r.ok()) r = Command.run(List.of("/sbin/ldconfig", "-p"));
        return r.ok() && r.stdout().contains(WEBKITGTK);
    }

    /** The WebView2 runtime: its registry entry (machine or user), or its folder. */
    static boolean webView2Installed() {
        for (String key : List.of("HKLM\\SOFTWARE\\WOW6432Node\\Microsoft\\EdgeUpdate\\Clients\\" + WEBVIEW2_KEY,
                "HKLM\\SOFTWARE\\Microsoft\\EdgeUpdate\\Clients\\" + WEBVIEW2_KEY,
                "HKCU\\Software\\Microsoft\\EdgeUpdate\\Clients\\" + WEBVIEW2_KEY)) {
            Command.Result r = Command.run(List.of("reg", "query", key, "/v", "pv"));
            if (r.ok() && r.stdout().matches("(?s).*pv\\s+REG_SZ\\s+[1-9].*")) return true;
        }
        String pf86 = Optional.ofNullable(System.getenv("ProgramFiles(x86)")).orElse("C:\\Program Files (x86)");
        return Files.isDirectory(Path.of(pf86, "Microsoft", "EdgeWebView", "Application"));
    }

    /** ID and ID_LIKE of /etc/os-release (e.g. "ubuntu debian"); "" elsewhere. */
    static String linuxDistribution() {
        try {
            Map<String, String> release = new java.util.HashMap<>();
            for (String line : Files.readAllLines(Path.of("/etc/os-release"))) {
                int eq = line.indexOf('=');
                if (eq > 0) release.put(line.substring(0, eq).strip(), line.substring(eq + 1).strip().replace("\"", ""));
            }
            return (release.getOrDefault("ID", "") + " " + release.getOrDefault("ID_LIKE", "")).strip().toLowerCase(Locale.ROOT);
        } catch (IOException e) {
            Log.swallowed(e);
            return "";
        }
    }

    /** How to install the engine: the command for this Linux distribution (or all of them), or the steps on Windows. */
    public static List<String> installSteps(String os, String distribution) {
        if (os.equals("macos")) return List.of();
        if (os.equals("windows")) {
            return List.of("Windows 11 includes it. On Windows 10, install the Evergreen WebView2 Runtime from Microsoft:",
                    WEBVIEW2_URL + " (Download the WebView2 Runtime, Evergreen Bootstrapper), then start the window again.");
        }
        List<String> words = List.of(distribution.split("\\s+"));
        String apt = "sudo apt install libwebkit2gtk-4.1-0          (Debian 12+, Ubuntu 22.04+, Linux Mint, Pop!_OS)";
        String dnf = "sudo dnf install webkit2gtk4.1                (Fedora, RHEL/Rocky/Alma 9+)";
        String zypper = "sudo zypper install libwebkit2gtk-4_1-0       (openSUSE)";
        String pacman = "sudo pacman -S webkit2gtk-4.1                 (Arch, Manjaro)";
        if (words.contains("debian") || words.contains("ubuntu")) return List.of(apt);
        if (words.contains("fedora") || words.contains("rhel") || words.contains("centos")) return List.of(dnf);
        if (words.contains("suse") || words.stream().anyMatch(w -> w.startsWith("opensuse"))) return List.of(zypper);
        if (words.contains("arch")) return List.of(pacman);
        return List.of(apt, dnf, zypper, pacman);
    }
}
