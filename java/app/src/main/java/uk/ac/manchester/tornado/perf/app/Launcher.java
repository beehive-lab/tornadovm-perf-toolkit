// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

/**
 * Entry point. A separate class from the JavaFX Application, so the app also starts from a plain
 * classpath (java -cp lib/*), without the JavaFX modules on the module path.
 */
public final class Launcher {
    private Launcher() {}

    public static void main(String[] args) {
        ToolkitApp.main(args);
    }
}
