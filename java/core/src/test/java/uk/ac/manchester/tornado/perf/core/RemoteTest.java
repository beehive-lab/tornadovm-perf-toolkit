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

/** GPU servers over a stand-in ssh; the server runs the Python edition's tornado-perf (as test_p2_remote_gate.py). */
class RemoteTest {
    static final Path ROOT = Path.of(System.getProperty("user.dir")).resolve("../..").normalize();
    static final Path DATA = ROOT.resolve("packages/tornado-perf-core/tests/data");
    static final Path VENV_PYTHON = ROOT.resolve(".venv/bin/python");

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

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void runOnTheServerThenListAndFetch() throws Exception {
        assumeTrue(Files.isExecutable(VENV_PYTHON), "the server side runs the Python edition from .venv");
        assumeTrue(Command.which("bash").isPresent() && Command.which("tar").isPresent(), "the stand-in ssh uses bash and tar");
        Path sdk = Files.createDirectories(tmp.resolve("sdk/bin"));
        for (String f : List.of("devices_mixed.txt", "bytecodes.txt")) Files.copy(DATA.resolve(f), sdk.resolve(f));
        Files.copy(DATA.resolve("fake_tornado.py"), sdk.resolve("tornado.py"));
        Path server = tmp.resolve("server.json");
        Files.writeString(server, "{\"sessions_dir\": " + Json.compact(tmp.resolve("server-sessions").toString()) + "}");
        Path fakeSsh = tmp.resolve("ssh");
        Files.writeString(fakeSsh, "#!/bin/sh\nexec " + Shell.quote(VENV_PYTHON.toString()) + " " + Shell.quote(DATA.resolve("fake_ssh.py").toString()) + " \"$@\"\n");
        fakeSsh.toFile().setExecutable(true);
        Remote.ssh = fakeSsh.toString();
        String remoteCmd = Shell.join(List.of(VENV_PYTHON.toString(), "-m", "tornado_perf_core.cli", "--settings", server.toString(),
                "--tornado-sdk", tmp.resolve("sdk").toString()));
        SessionStore store = new SessionStore(tmp.resolve("local-sessions"));

        Object[] r = Remote.remoteSession("me@gpu-box", List.of("compare", "--target", "ptx:2:0", "--target", "java", "--task", "compute.mxm",
                "--", "-cp", "a.jar", "M"), store, remoteCmd);
        Session s = (Session) r[0];
        assertEquals("me@gpu-box", s.json().get("environment").get("remote_host").asText());
        assertEquals("remote:me@gpu-box", s.origin());
        assertEquals(2, s.children().size());  // child sessions were copied too
        for (String c : s.children()) {
            assertTrue(Files.isRegularFile(store.path(c).resolve("session.json")));
            assertEquals("remote:me@gpu-box", store.get(c).origin());
        }
        List<Session> children = new ArrayList<>();
        for (String c : s.children()) children.add(store.get(c));
        assertEquals(2, Comparison.compare(children).get("rows").size());

        JsonNode listed = Remote.listRemote("me@gpu-box", remoteCmd);
        List<String> ids = new ArrayList<>();
        listed.forEach(x -> ids.add(x.get("id").asText()));
        assertTrue(ids.contains(s.id()), ids.toString());

        SessionStore.deleteTree(store.path(s.id()));
        assertEquals(s.id(), Remote.fetchById("me@gpu-box", s.id(), store, remoteCmd).id());
        assertTrue(Files.isRegularFile(store.path(s.id()).resolve("session.json")));

        Exception e = assertThrows(IllegalArgumentException.class, () -> Remote.fetchById("me@gpu-box", "no-such-session", store, remoteCmd));
        assertTrue(e.getMessage().startsWith("Copying no-such-session from me@gpu-box failed"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> Remote.listRemote("me@gpu-box", "/nonexistent/tornado-perf"));
        assertTrue(e.getMessage().startsWith("Remote command failed on me@gpu-box"), e.getMessage());
    }
}
