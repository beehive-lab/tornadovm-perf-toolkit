// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.BiConsumer;

/**
 * Expected results kept in a JSON file (golden data). A test reads them with {@link #want} and compares with
 * {@link #check}. With {@code -Dtornado.perf.updateFixtures=true} it records the actual values instead, and
 * {@link #close} rewrites the file in its own format (PyJson, indent 1, the same final newline or none), so the change
 * is a reviewable diff of the values that changed. Use it when behaviour changes on purpose; say why in the commit.
 */
public final class Golden implements AutoCloseable {
    public static final String UPDATE = "tornado.perf.updateFixtures";
    final Path file;
    final JsonNode expected;
    final JsonNode actual;
    final boolean newline;

    public Golden(Path file) {
        this.file = file;
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            this.newline = text.endsWith("\n");
            this.expected = Json.parse(text);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        this.actual = expected.deepCopy();
    }

    public static boolean updating() {
        return Boolean.getBoolean(UPDATE);
    }

    /** The expected value at a JSON Pointer ("/advice/heavy"); the whole document for "". */
    public JsonNode want(String pointer) {
        return expected.at(pointer);
    }

    /** Compare {@code got} with the expected value at {@code pointer}, or, when updating, record it there. */
    public void check(String pointer, JsonNode got, BiConsumer<JsonNode, JsonNode> compare) {
        if (updating()) set(pointer, got == null ? Json.MAPPER.nullNode() : got.deepCopy());
        else compare.accept(want(pointer), got);
    }

    /** {@link #check} for a text value. */
    public void check(String pointer, String got, BiConsumer<JsonNode, JsonNode> compare) {
        check(pointer, Json.MAPPER.getNodeFactory().textNode(got), compare);
    }

    void set(String pointer, JsonNode value) {
        int slash = pointer.lastIndexOf('/');
        JsonNode parent = actual.at(pointer.substring(0, slash));
        String key = pointer.substring(slash + 1).replace("~1", "/").replace("~0", "~");
        if (parent instanceof ObjectNode o) o.set(key, value);
        else if (parent instanceof ArrayNode a) a.set(Integer.parseInt(key), value);
        else throw new IllegalArgumentException("No place for " + pointer + " in " + file);
    }

    /** The file as {@link #write} writes it: PyJson with indent 1, and its final newline if it had one. */
    public static String format(JsonNode n, boolean newline) {
        return PyJson.pyJson(n, 1) + (newline ? "\n" : "");
    }

    @Override
    public void close() {
        if (!updating() || actual.equals(expected)) return;
        try {
            Files.writeString(file, format(actual, newline), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A copy of a fixture folder (e.g. recorded sessions) to work on, so tests never write into the fixtures. */
    public static Path copyTree(Path from, Path to) throws IOException {
        try (java.util.stream.Stream<Path> w = Files.walk(from)) {
            for (Path p : w.toList()) {
                Path out = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(out);
                else Files.copy(p, out, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
        return to;
    }

    /** A pointer segment for a key ("a/b" -> "a~1b"). */
    public static String key(String k) {
        return k.replace("~", "~0").replace("/", "~1");
    }
}
