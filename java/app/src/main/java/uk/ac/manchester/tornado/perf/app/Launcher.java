// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

import uk.ac.manchester.tornado.perf.cli.Cli;

/**
 * Entry point. With a command ({@code system}, {@code run}, ...) it is the {@code tornado-perf} command line;
 * otherwise the desktop window ({@link DesktopApp}).
 */
public final class Launcher {
    private Launcher() {}

    public static void main(String[] args) {
        // "tornado-perf COMMAND ...": the command line; anything else starts the desktop window
        if (Cli.isCommandLine(args)) {
            Cli.main(args);
        }
        DesktopApp.main(args);
    }
}
