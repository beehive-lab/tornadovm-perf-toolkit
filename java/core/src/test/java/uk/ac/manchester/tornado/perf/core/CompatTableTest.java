// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** docs/COMPATIBILITY.md matches the matrix, and the backend table matches how devices are parsed. */
class CompatTableTest {
    private static final Path DOC = Path.of(System.getProperty("user.dir")).getParent().getParent().resolve("docs/COMPATIBILITY.md");

    @Test
    void theCompatibilityPageMatchesTheMatrix() throws Exception {
        String made = CompatTable.markdown();
        if (Golden.updating()) Files.writeString(DOC, made, StandardCharsets.UTF_8);
        assertEquals(Files.readString(DOC, StandardCharsets.UTF_8), made,
                "docs/COMPATIBILITY.md is out of date: run mvn test -D" + Golden.UPDATE + "=true");
    }

    @Test
    void everyBackendIsFoundFromItsDriverLine() {
        for (Backends.Backend b : Backends.ALL) {
            if (b.id().equals("java")) continue;
            assertEquals(b.id(), Devices.normalizeBackend(b.driver()), b.toString());
            assertEquals(b.id(), Devices.normalizeBackend(b.driver() + "Driver"), b.toString());
        }
    }

    @Test
    void theMatrixUsesOnlyKnownNamesAndListsWhatIsUnconfirmed() {
        assertFalse(Compat.rules().isEmpty());  // rules() rejects unknown tools, backends, vendors, types and systems
        assertEquals(new java.util.TreeSet<>(Tools.names().keySet()), new java.util.TreeSet<>(CompatTable.TOOLS));
        String md = CompatTable.markdown();
        long open = Compat.rules().stream().filter(r -> !r.path("verified").asBoolean(false)).count();
        assertTrue(md.contains(open + " of " + Compat.rules().size() + " rules are not confirmed yet"), md);
    }
}
