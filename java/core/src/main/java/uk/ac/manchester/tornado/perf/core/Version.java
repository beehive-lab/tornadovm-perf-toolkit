// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/** The toolkit's version and the bundled Plotly.js version, from version.properties (filled in by Maven). */
public final class Version {
    private Version() {}

    private static final Properties P = new Properties();

    static {
        try (InputStream in = Version.class.getResourceAsStream("/tornado-perf/version.properties")) {
            if (in != null) P.load(in);
        } catch (IOException ignored) {
            Log.swallowed(ignored);
            // the defaults below
        }
    }

    /** The toolkit's version: the Maven version, or the release's (e.g. 1.2.3). */
    public static final String TOOLKIT = P.getProperty("version", "dev");

    /** The Plotly.js version of the WebJar the toolkit ships (names its resource path). */
    public static final String PLOTLY = P.getProperty("plotly", "");
}
