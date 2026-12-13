// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

import uk.ac.manchester.tornado.perf.cli.Cli;

/**
 * Entry point. A separate class from the JavaFX Application, so the app also starts from a plain
 * classpath (java -cp lib/*), without the JavaFX modules on the module path. With a command
 * ({@code system}, {@code run}, ...) it is the {@code tornado-perf} command line instead.
 */
public final class Launcher {
    private Launcher() {}

    public static void main(String[] args) {
        // "tornado-perf COMMAND ...": the command line (no JavaFX); anything else starts the desktop app
        if (Cli.isCommandLine(args)) {
            Cli.main(args);
        }
        // No AWT before JavaFX: on macOS starting AWT first (e.g. java.awt.Taskbar for the Dock icon)
        // leaves the WebView blank. The Dock icon comes from run.sh (-Xdock:icon) or the packaged app.
        ToolkitApp.main(args);
    }
}
