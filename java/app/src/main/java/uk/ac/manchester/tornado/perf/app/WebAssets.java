// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

import uk.ac.manchester.tornado.perf.core.AppDirs;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/** The UI files (shared with the Python edition) and Plotly.js, copied to a local folder and loaded from file://. */
final class WebAssets {
    static final String VERSION = "0.1.0";
    static final List<String> FILES = List.of("index.html", "app.js", "style.css", "logo.png", "icon.png");
    static final String PLOTLY = "/META-INF/resources/webjars/plotly.js-dist-min/4.3.1/plotly.min.js";
    static final List<String> EXAMPLES = List.of("sample-profile.json", "sample-bytecodes.log", "MatMul.java");

    private WebAssets() {}

    static final String PLOTLY_TAG = "<script src=\"plotly.min.js\"></script>";

    static Path prepare() {
        Path dest = AppDirs.cache().resolve("web-java-" + VERSION);
        copy("/tornado-perf/web/", FILES, dest);
        copyOne(PLOTLY, dest.resolve("plotly.min.js"));
        // Plotly (4.5 MB) is not loaded by the page: on macOS the WebView's file loader can hang on it
        // (the window stays white). The app hands it to the page after loading (see ToolkitApp).
        try {
            Path index = dest.resolve("index.html");
            String html = Files.readString(index);
            if (html.contains(PLOTLY_TAG)) Files.writeString(index, html.replace(PLOTLY_TAG, "<!-- plotly.min.js: added by the app -->"));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot prepare " + dest + ": " + e.getMessage(), e);
        }
        return dest;
    }

    static Path examples() {
        Path dest = AppDirs.cache().resolve("examples-" + VERSION);
        copy("/tornado-perf/examples/", EXAMPLES, dest);
        return dest;
    }

    private static void copy(String prefix, List<String> names, Path dest) {
        for (String name : names) copyOne(prefix + name, dest.resolve(name));
    }

    private static void copyOne(String resource, Path target) {
        try (InputStream in = WebAssets.class.getResourceAsStream(resource)) {
            if (in == null) return;  // optional file (e.g. a missing icon)
            byte[] data = in.readAllBytes();
            Files.createDirectories(target.getParent());
            if (!Files.exists(target) || !Arrays.equals(Files.readAllBytes(target), data)) Files.write(target, data);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot prepare " + target + ": " + e.getMessage(), e);
        }
    }
}
