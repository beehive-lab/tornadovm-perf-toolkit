// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** GPU servers over ssh: argument quoting and the safe archive reader (a whole round trip is in the app module's RemoteServerTest). */
class RemoteTest {
    static final Path ROOT = Path.of(System.getProperty("user.dir")).resolve("../..").normalize();
    static final Path DATA = ROOT.resolve("java/testdata");

    @TempDir
    Path tmp;

    @AfterEach
    void restore() {
        Remote.ssh = "ssh";
    }

    @Test
    void hostsThatLookLikeOptionsAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> Remote.remote("-oProxyCommand=evil", "tornado-perf", List.of("list")));
        List<String> cmd = Remote.remote("me@host", "tornado-perf", List.of("run", "--", "-cp", "a b.jar"));
        assertEquals("tornado-perf run -- -cp 'a b.jar'", cmd.get(cmd.size() - 1));
        assertEquals(List.of("ssh", "-o", "BatchMode=yes", "me@host"), cmd.subList(0, 4));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void onlyFilesAndFoldersInsideTheSessionAreExtracted() throws Exception {
        assumeTrue(Command.which("python3").isPresent(), "builds the archive with Python's tarfile");
        Path tgz = tmp.resolve("x.tgz");
        String script = """
                import io, sys, tarfile
                with tarfile.open(sys.argv[1], "w:gz", format=tarfile.GNU_FORMAT) as t:
                    def add(name, data=b"", kind=tarfile.REGTYPE, link=""):
                        i = tarfile.TarInfo(name); i.type = kind; i.size = len(data); i.linkname = link
                        t.addfile(i, io.BytesIO(data) if data else None)
                    add("s1", kind=tarfile.DIRTYPE)
                    add("s1/session.json", b'{"id": "s1"}')
                    add("s1/pass-1/" + "x" * 150 + ".log", b"long name")
                    add("s1/pass-1/big.bin", b"\\x00" * 70000)
                    add("s1/../evil.txt", b"no")
                    add("/abs.txt", b"no")
                    add("other/file.txt", b"no")
                    add("s1/link", kind=tarfile.SYMTYPE, link="/etc/passwd")
                """;
        Path py = tmp.resolve("mk.py");
        Files.writeString(py, script);
        assertEquals(0, new ProcessBuilder("python3", py.toString(), tgz.toString()).inheritIO().start().waitFor());
        Path root = Files.createDirectories(tmp.resolve("store"));
        Remote.extract(new GZIPInputStream(new ByteArrayInputStream(Files.readAllBytes(tgz))), "s1", root);
        assertEquals("{\"id\": \"s1\"}", Files.readString(root.resolve("s1/session.json")));
        assertEquals("long name", Files.readString(root.resolve("s1/pass-1/" + "x".repeat(150) + ".log")));
        assertEquals(70000, Files.size(root.resolve("s1/pass-1/big.bin")));
        assertFalse(Files.exists(tmp.resolve("evil.txt")) || Files.exists(root.resolve("evil.txt")));
        assertFalse(Files.exists(root.resolve("other")));
        assertFalse(Files.exists(root.resolve("s1/link"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
    }
}
