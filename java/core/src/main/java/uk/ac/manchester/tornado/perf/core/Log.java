// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import java.util.Locale;

/**
 * Diagnostics for people: with {@code tornado-perf --debug} or {@code TORNADO_PERF_DEBUG=1} the toolkit says on
 * stderr what it detects, which commands it runs and which errors it passes over (a vendor tool that is not found, a
 * file that cannot be read). Off by default; it never writes to stdout, so --json documents and the MCP stream stay
 * clean.
 */
public final class Log {
    private Log() {}

    private static volatile boolean enabled = fromEnvironment();

    static boolean fromEnvironment() {
        String v = System.getenv("TORNADO_PERF_DEBUG");
        if (v == null) v = System.getProperty("tornado.perf.debug");
        return v != null && !v.isBlank() && !v.equals("0") && !v.equalsIgnoreCase("false");
    }

    public static boolean enabled() { return enabled; }

    public static void enable(boolean on) { enabled = on; }

    public static void debug(String message) {
        if (enabled) System.err.println("[tornado-perf debug] " + message);
    }

    public static void debug(String format, Object... args) {
        if (enabled) debug(String.format(Locale.ROOT, format, args));
    }

    /** An exception the code handles by going on (a fallback, an optional file): where and what. */
    public static void swallowed(Throwable t) {
        if (!enabled) return;
        StackTraceElement at = StackWalker.getInstance().walk(s -> s.skip(1).findFirst()).map(f -> f.toStackTraceElement()).orElse(null);
        debug("passed over at " + (at == null ? "?" : at.getClassName().replaceAll(".*\\.", "") + "." + at.getMethodName() + ":"
                + at.getLineNumber()) + ": " + t);
    }
}
