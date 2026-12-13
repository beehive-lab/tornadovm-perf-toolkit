// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

/**
 * The former main class of the {@code tornado-perf} command line, kept so that scripts and launchers that name it keep
 * working. The command line is {@link uk.ac.manchester.tornado.perf.cli.TornadoPerf} in the {@code cli} module.
 */
public final class TornadoPerf {
    private TornadoPerf() {}

    public static void main(String[] args) {
        uk.ac.manchester.tornado.perf.cli.TornadoPerf.main(args);
    }
}
