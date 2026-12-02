// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** "Copy as command" builds the same tornado-perf command lines as the Python edition (commands.json). */
class CommandsParityTest {
    @Test
    void sameCommandsAsPython() throws Exception {
        JsonNode cases;
        try (InputStream in = getClass().getResourceAsStream("/parity/commands.json")) {
            cases = Json.MAPPER.readTree(in);
        }
        for (JsonNode c : cases) {
            if (c.has("case")) {
                JsonNode k = c.get("case");
                List<String> args = Commands.codeArgs(k.get(0).asText(), k.get(1), Json.strings(k.get(2)), k.get(3).asText(),
                        k.get(4).isNull() ? null : Json.strings(k.get(4)), k.get(5).isNull() ? null : k.get(5));
                assertEquals(Json.strings(c.get("args")), args);
                assertEquals(c.get("posix").asText(), Commands.commandLine(args, "", false));
                assertEquals(c.get("windows").asText(), Commands.commandLine(args, "me@gpu", true));
            } else if (c.has("trace")) {
                assertEquals(Json.strings(c.get("args")), Commands.appArgs(c.get("trace"), "", null));
            } else {
                JsonNode j = c.get("jvm");
                assertEquals(Json.strings(c.get("args")), Commands.jvmArgs(j.get(0).asLong(), j.get(1).asText(), null, j.get(3).asDouble()));
            }
        }
    }
}
