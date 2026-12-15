// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Every expected-results file is in the format Golden writes, so an update changes only the values that changed. */
class GoldenTest {
    @Test
    void everyExpectedFileIsInGoldensFormat() throws Exception {
        Path java = Path.of(System.getProperty("user.dir")).getParent();
        List<Path> files;
        try (Stream<Path> w = Files.walk(java)) {
            files = w.filter(p -> List.of("expected.json", "compat.json").contains(p.getFileName().toString())
                    && p.toString().replace('\\', '/').contains("src/test/resources")).toList();  // Windows separates with backslashes
        }
        assertTrue(files.size() >= 7, files.toString());
        for (Path f : files) {
            String text = Files.readString(f, StandardCharsets.UTF_8);
            assertEquals(text, Golden.format(Json.parse(text), text.endsWith("\n")), f.toString());
        }
    }
}
