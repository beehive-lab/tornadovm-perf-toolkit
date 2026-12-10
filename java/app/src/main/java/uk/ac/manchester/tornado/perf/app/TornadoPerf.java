// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

/** The {@code tornado-perf} command (always the command line; the desktop app starts from {@link Launcher}). */
public final class TornadoPerf {
    private TornadoPerf() {}

    public static void main(String[] args) {
        Cli.main(args);
    }
}
