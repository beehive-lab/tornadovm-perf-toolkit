// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

/**
 * Entry point. A separate class from the JavaFX Application, so the app also starts from a plain
 * classpath (java -cp lib/*), without the JavaFX modules on the module path.
 */
public final class Launcher {
    private Launcher() {}

    public static void main(String[] args) {
        System.setProperty("apple.awt.application.name", "TornadoVM Performance Toolkit");
        setTaskbarIcon();
        ToolkitApp.main(args);
    }

    /** macOS Dock / Windows taskbar: the toolkit's icon instead of Java's (best effort). */
    static void setTaskbarIcon() {
        if (Boolean.getBoolean("java.awt.headless")) return;
        try (var in = Launcher.class.getResourceAsStream("/tornado-perf/web/icon.png")) {
            if (in == null || !java.awt.Taskbar.isTaskbarSupported()) return;
            java.awt.Taskbar taskbar = java.awt.Taskbar.getTaskbar();
            if (taskbar.isSupported(java.awt.Taskbar.Feature.ICON_IMAGE)) taskbar.setIconImage(javax.imageio.ImageIO.read(in));
        } catch (Exception | Error e) {
            // no desktop, or not allowed: keep the default icon
        }
    }
}
