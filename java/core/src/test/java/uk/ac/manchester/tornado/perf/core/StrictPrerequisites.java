// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestExecutionExceptionHandler;
import org.opentest4j.TestAbortedException;

import java.util.List;
import java.util.Locale;

/**
 * Tests skip themselves when the machine lacks what their stand-ins need (Python 3 for the stand-in TornadoVM and
 * vendor tools, a display for the window). That keeps a contributor's build green, but in CI it would hide lost
 * coverage. With {@code -Dtornado.perf.strict=true} (tools/ci.py sets it) such a skip fails the test instead. Skips for
 * other reasons (the operating system, a real vendor tool installed on the machine) stay skips.
 *
 * <p>Registered for every test through JUnit's extension auto-detection (src/test/resources/META-INF/services).
 */
public final class StrictPrerequisites implements TestExecutionExceptionHandler {
    /** Words in a skip's message that name a missing prerequisite of the test setup. */
    static final List<String> PREREQUISITES = List.of("python", "display", "xvfb");

    static boolean strict() { return Boolean.getBoolean("tornado.perf.strict"); }

    @Override
    public void handleTestExecutionException(ExtensionContext context, Throwable t) throws Throwable {
        if (t instanceof TestAbortedException && strict()) {
            String msg = String.valueOf(t.getMessage()).toLowerCase(Locale.ROOT);
            if (PREREQUISITES.stream().anyMatch(msg::contains)) {
                throw new AssertionError("Skipped for a missing prerequisite, but -Dtornado.perf.strict=true: " + t.getMessage(), t);
            }
        }
        throw t;
    }
}
