// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.cli;

/** The {@code tornado-perf} command (always the command line, never the desktop app). */
public final class TornadoPerf {
    private TornadoPerf() {}

    public static void main(String[] args) {
        Cli.main(args);
    }
}
