// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import uk.ac.manchester.tornado.perf.core.AgentApi;
import uk.ac.manchester.tornado.perf.core.AgentError;
import uk.ac.manchester.tornado.perf.core.AgentPolicy;
import uk.ac.manchester.tornado.perf.core.Command;
import uk.ac.manchester.tornado.perf.core.Comparison;
import uk.ac.manchester.tornado.perf.core.Json;
import uk.ac.manchester.tornado.perf.core.Projects;
import uk.ac.manchester.tornado.perf.core.Remote;
import uk.ac.manchester.tornado.perf.core.Session;
import uk.ac.manchester.tornado.perf.core.SessionStore;
import uk.ac.manchester.tornado.perf.core.Settings;
import uk.ac.manchester.tornado.perf.core.Shell;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** GPU servers end to end: a stand-in ssh runs the command locally, and the server is this edition's own tornado-perf command
 *  line (another JVM with the test classpath), with the stand-in TornadoVM launcher. */
@DisabledOnOs(OS.WINDOWS)
class RemoteServerTest {
    static final Path DATA = Path.of(System.getProperty("user.dir")).resolve("../testdata").normalize();

    @TempDir
    Path tmp;
    String python;
    Path sdk;

    @BeforeEach
    void setUp() throws Exception {
        python = Command.which("python3").or(() -> Command.which("python")).map(Path::toString).orElse(null);
        assumeTrue(python != null, "the stand-in ssh and TornadoVM launcher need Python");
        assumeTrue(Command.which("bash").isPresent() && Command.which("tar").isPresent(), "the stand-in ssh uses bash and tar");
        sdk = tmp.resolve("sdk");
        Path bin = Files.createDirectories(sdk.resolve("bin"));
        for (String f : List.of("devices_mixed.txt", "bytecodes.txt")) Files.copy(DATA.resolve(f), bin.resolve(f));
        Files.copy(DATA.resolve("fake_tornado.py"), bin.resolve("tornado.py"));
        Path fakeSsh = tmp.resolve("ssh");
        Files.writeString(fakeSsh, "#!/bin/sh\nexec " + Shell.quote(python) + " " + Shell.quote(DATA.resolve("fake_ssh.py").toString()) + " \"$@\"\n");
        assertTrue(fakeSsh.toFile().setExecutable(true));
        Remote.ssh = fakeSsh.toString();
    }

    @AfterEach
    void restore() {
        Remote.ssh = "ssh";
    }

    /** The server's tornado-perf: this edition's command line with its own settings (sessions folder) and the stand-in SDK. */
    String serverCommand() throws Exception {
        Path server = tmp.resolve("server.json");
        Files.writeString(server, "{\"sessions_dir\": " + Json.compact(tmp.resolve("server-sessions").toString()) + "}");
        String java = ProcessHandle.current().info().command().orElse("java");
        return Shell.join(List.of(java, "-cp", System.getProperty("java.class.path"), TornadoPerf.class.getName(),
                "--settings", server.toString(), "--tornado-sdk", sdk.toString()));
    }

    @Test
    void runOnTheServerThenListAndFetch() throws Exception {
        String remoteCmd = serverCommand();
        SessionStore store = new SessionStore(tmp.resolve("local-sessions"));
        Object[] r = Remote.remoteSession("me@gpu-box", List.of("compare", "--target", "ptx:2:0", "--target", "java", "--task", "compute.mxm",
                "--", "-cp", "a.jar", "M"), store, remoteCmd);
        Session s = (Session) r[0];
        assertEquals("me@gpu-box", s.json().get("environment").get("remote_host").asText());
        assertEquals("remote:me@gpu-box", s.origin());
        assertEquals(2, s.children().size());  // child sessions were copied too
        List<Session> children = new ArrayList<>();
        for (String c : s.children()) {
            assertTrue(Files.isRegularFile(store.path(c).resolve("session.json")));
            assertEquals("remote:me@gpu-box", store.get(c).origin());
            children.add(store.get(c));
        }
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

    @Test
    void anAgentRunsOnAnAllowedRemoteHost() throws Exception {
        Settings settings = new Settings();
        settings.tornadoSdk = sdk.toString();
        settings.sessionsDir = tmp.resolve("sessions").toString();
        Path work = Files.createDirectories(tmp.resolve("work"));
        AgentApi api = new AgentApi(settings, AgentPolicy.load(null, null, List.of(work.toString()), null, false, null), false);
        try {
            api.settings.remoteCommand = serverCommand();
            assertEquals("policy-denied", error(api, "environment", AgentApi.args("host", "me@gpu")).get("code").asText());
            api.policy.remoteHosts.add("me@gpu");
            List<String> keys = new ArrayList<>();
            call(api, "environment", AgentApi.args("host", "me@gpu")).get("targets").forEach(t -> keys.add(t.get("key").asText()));
            assertTrue(keys.contains("ptx:2:0"), keys.toString());
            assertEquals("policy-denied", error(api, "start_profile", AgentApi.args("host", "me@gpu", "app",
                    AgentApi.args("classpath", "/x", "main_class", "M"), "targets", List.of("ptx:2:0"))).get("code").asText());
            ObjectNode project = Json.object();
            project.put("id", "mm").put("name", "mm").put("source", "manual").put("folder", "").put("created", "");
            project.putObject("config").put("main_class", "demo.Main").put("classpath", "a")
                    .set("app_args", Json.toArray(List.of("--heavy-transfers")));
            ((ObjectNode) project.get("config")).set("device_tasks", Json.toArray(List.of("compute.mxm")));
            new Projects(tmp.resolve("projects")).save(project); // the server's settings put projects beside its sessions folder
            assertEquals("mm", call(api, "projects", AgentApi.args("host", "me@gpu")).at("/projects/0/id").asText());
            ObjectNode started = call(api, "start_profile", AgentApi.args("host", "me@gpu", "project", "mm", "targets", List.of("ptx:2:0"), "wait_s", 0));
            assertTrue(started.get("session").asText().startsWith("remote-"));
            ObjectNode done = call(api, "job_status", AgentApi.args("session", started.get("session").asText(), "wait_s", 120));
            assertEquals("completed", done.get("status").asText(), done.toString());
            assertEquals("me@gpu", done.at("/remote/host").asText());
            assertEquals(3, done.get("repetitions").asInt());
            assertEquals("transfers-dominate", done.at("/findings/0/id").asText());
            boolean onHost = false;
            for (JsonNode a : done.get("next_actions")) {
                if (a.get("tool").asText().equals("start_profile") && a.at("/arguments/host").asText().equals("me@gpu")) onHost = true;
            }
            assertTrue(onHost, done.get("next_actions").toString());
            ObjectNode again = call(api, "rerun", AgentApi.args("session", done.get("session").asText(), "wait_s", 120));
            assertEquals("completed", again.get("status").asText());
            ObjectNode e = error(api, "start_profile", AgentApi.args("host", "me@gpu", "project", "nope", "targets", List.of("ptx:2:0"), "wait_s", 120));
            assertEquals("unknown-project", e.at("/details/remote_error_code").asText(), e.toString());
        } finally {
            api.shutdown(15_000);
        }
    }

    static ObjectNode call(AgentApi api, String tool, ObjectNode args) {
        return api.call(tool, args, null, null);
    }

    static ObjectNode error(AgentApi api, String tool, ObjectNode args) {
        return assertThrows(AgentError.class, () -> call(api, tool, args)).toJson();
    }
}
