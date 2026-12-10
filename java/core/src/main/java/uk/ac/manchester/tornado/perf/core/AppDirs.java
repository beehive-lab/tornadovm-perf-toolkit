// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import java.nio.file.Path;

/**
 * Per-user folders for settings and sessions (the platformdirs layout, so earlier installations' folders stay in
 * use): Linux ~/.local/share and ~/.config (XDG), macOS ~/Library/Application
 * Support, Windows %LOCALAPPDATA%\tornadovm-perf-toolkit\tornadovm-perf-toolkit.
 */
public final class AppDirs {
    public static final String APP = "tornadovm-perf-toolkit";

    private AppDirs() {}

    private static Path home() { return Path.of(System.getProperty("user.home")); }

    private static Path env(String name, Path fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : Path.of(v);
    }

    private static Path windows() {
        return env("LOCALAPPDATA", home().resolve("AppData").resolve("Local")).resolve(APP).resolve(APP);
    }

    public static Path data() {
        if (Command.IS_WINDOWS) return windows();
        if (Command.IS_MAC) return home().resolve("Library/Application Support").resolve(APP);
        return env("XDG_DATA_HOME", home().resolve(".local/share")).resolve(APP);
    }

    public static Path config() {
        if (Command.IS_WINDOWS) return windows();
        if (Command.IS_MAC) return home().resolve("Library/Application Support").resolve(APP);
        return env("XDG_CONFIG_HOME", home().resolve(".config")).resolve(APP);
    }

    public static Path cache() {
        if (Command.IS_WINDOWS) return windows().resolve("Cache");
        if (Command.IS_MAC) return home().resolve("Library/Caches").resolve(APP);
        return env("XDG_CACHE_HOME", home().resolve(".cache")).resolve(APP);
    }
}
