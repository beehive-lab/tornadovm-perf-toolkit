// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

/**
 * Remote capture: run {@code tornado-perf} on a headless GPU server over SSH, analyze locally.
 *
 * <p>Uses the system {@code ssh} client with the user's own configuration and keys (no passwords or keys are handled
 * here). The toolkit's command line must be installed on the server. Sessions are copied back as a tar stream, so
 * nothing needs to be shared between the machines.
 */
public final class Remote {
    /** The ssh client (a stand-in in tests, also the app module's). */
    public static volatile String ssh = "ssh";

    private Remote() {}

    static List<String> remote(String host, String remoteCommand, List<String> args) {
        if (host == null || host.isEmpty() || host.startsWith("-")) throw new IllegalArgumentException("Invalid remote host.");
        // ssh joins its arguments into one command line for the remote (POSIX) shell: quote every argument.
        StringBuilder line = new StringBuilder(remoteCommand);
        for (String a : args) line.append(' ').append(Shell.quote(a));
        return List.of(ssh, "-o", "BatchMode=yes", host, line.toString());
    }

    private static String tail(String s, int n) {
        s = s.strip();
        return s.length() > n ? s.substring(s.length() - n) : s;
    }

    /** Run {@code tornado-perf --json ARGS} on the host and return its JSON document. */
    public static JsonNode runRemote(String host, List<String> args, String remoteCommand, Duration timeout) {
        List<String> all = new ArrayList<>(List.of("--json"));
        all.addAll(args);
        Command.Result r = Command.run(remote(host, remoteCommand, all), timeout, null, null);
        JsonNode data;
        try {
            data = Json.MAPPER.readTree(r.stdout());
            if (data == null || !data.isObject()) throw new IOException("not a JSON object");
        } catch (IOException e) {
            throw new IllegalArgumentException("Remote command failed on " + host + ": " + tail(r.stderr().isBlank() ? r.stdout() : r.stderr(), 600));
        }
        if (data.has("error")) throw new IllegalArgumentException(host + ": " + data.get("error").asText());
        return data;
    }

    /** Copy a remote session folder (and its child sessions' folders) into the local store. */
    public static Session fetch(String host, String remoteFolder, SessionStore store) throws IOException {
        String folder = remoteFolder.replaceAll("/+$", "");
        int cut = folder.lastIndexOf('/');
        String parent = cut < 0 ? "" : folder.substring(0, cut), name = folder.substring(cut + 1);
        fetchOne(host, parent, name, store);
        Session session = store.get(name);
        session.json().set("children", Json.toArray(store.validIds(session.children())));
        for (String child : session.children()) {
            if (!Files.exists(store.path(child))) {
                fetchOne(host, parent, child, store);
                markRemote(store, child, host);
            }
        }
        ObjectNode env = session.json().path("environment").isObject() ? (ObjectNode) session.json().get("environment") : session.json().putObject("environment");
        env.put("remote_host", host);
        session.origin("remote:" + host);  // recorded elsewhere: re-runs show the command first
        store.save(session);
        return session;
    }

    private static void markRemote(SessionStore store, String id, String host) {
        try {
            Session child = store.get(id);
            child.origin("remote:" + host);
            store.save(child);
        } catch (IOException | RuntimeException ignored) {
            Log.swallowed(ignored);
            // not a session
        }
    }

    static void fetchOne(String host, String parent, String name, SessionStore store) throws IOException {
        store.path(name);  // validates the name
        Process p = new ProcessBuilder(remote(host, "tar", List.of("-C", parent, "-czf", "-", name))).start();
        p.getOutputStream().close();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Thread errPump = new Thread(() -> {
            try (InputStream in = p.getErrorStream()) {
                in.transferTo(err);
            } catch (IOException ignored) {
                Log.swallowed(ignored);
                // process gone
            }
        });
        errPump.setDaemon(true);
        errPump.start();
        IOException failure = null;
        try (InputStream in = p.getInputStream()) {
            try {
                extract(new GZIPInputStream(in), name, store.root());
            } catch (EOFException e) {
                // empty or cut stream: the exit code below says why
            } catch (IOException e) {
                failure = e;
            }
            in.transferTo(OutputStream.nullOutputStream());
        }
        int code;
        try {
            if (!p.waitFor(600, TimeUnit.SECONDS)) p.destroyForcibly();
            errPump.join(5000);
            code = p.isAlive() ? -1 : p.exitValue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
            throw new IOException("interrupted");
        }
        if (code != 0) {
            throw new IllegalArgumentException("Copying " + name + " from " + host + " failed: " + tail(err.toString(StandardCharsets.UTF_8), 400));
        }
        if (failure != null) throw failure;
    }

    /**
     * Extract a tar stream (ustar, GNU long names, pax paths) into {@code root}: only plain files and folders inside
     * the session folder {@code name}; links, devices, absolute paths and ".." are skipped.
     */
    static void extract(InputStream in, String name, Path root) throws IOException {
        byte[] header = new byte[512];
        String longName = null;
        Path base = root.toAbsolutePath().normalize();
        while (true) {
            if (!readFully(in, header)) return;
            boolean zero = true;
            for (byte b : header) if (b != 0) { zero = false; break; }
            if (zero) return;  // end of archive
            String path = field(header, 0, 100);
            String prefix = field(header, 345, 155);
            if (!prefix.isEmpty() && "ustar".equals(field(header, 257, 5))) path = prefix + "/" + path;
            long size = octal(header, 124, 12);
            char type = (char) header[156];
            if (type == 'L' || type == 'x') {  // GNU long name / pax extended header for the next entry
                byte[] data = readData(in, size);
                if (type == 'L') {
                    longName = new String(data, StandardCharsets.UTF_8).replace("\0", "");
                } else {
                    for (String rec : new String(data, StandardCharsets.UTF_8).split("\n")) {
                        int sp = rec.indexOf(' ');
                        if (sp > 0 && rec.startsWith("path=", sp + 1)) longName = rec.substring(sp + 6);
                    }
                }
                continue;
            }
            if (longName != null) {
                path = longName;
                longName = null;
            }
            if (type == 'g') {  // pax global header
                skip(in, size + pad(size));
                continue;
            }
            boolean file = type == '0' || type == '\0' || type == '7', dir = type == '5';
            List<String> parts = new ArrayList<>(List.of(path.replace('\\', '/').split("/")));
            parts.removeIf(s -> s.isEmpty() || s.equals("."));
            boolean ok = (file || dir) && !path.startsWith("/") && !parts.contains("..") && !parts.isEmpty() && parts.get(0).equals(name);
            Path target = base.resolve(String.join("/", parts)).normalize();
            if (!ok || !target.startsWith(base)) {
                skip(in, size + pad(size));
                continue;
            }
            if (dir) {
                Files.createDirectories(target);
                skip(in, size + pad(size));
            } else {
                Files.createDirectories(target.getParent());
                try (OutputStream out = Files.newOutputStream(target)) {
                    copy(in, out, size);
                }
                skip(in, pad(size));
            }
        }
    }

    private static long pad(long size) { return (512 - size % 512) % 512; }

    private static String field(byte[] h, int off, int len) {
        int end = off;
        while (end < off + len && h[end] != 0) end++;
        return new String(h, off, end - off, StandardCharsets.UTF_8);
    }

    private static long octal(byte[] h, int off, int len) {
        if ((h[off] & 0x80) != 0) {  // GNU base-256 for large files
            long v = h[off] & 0x7f;
            for (int i = off + 1; i < off + len; i++) v = (v << 8) | (h[i] & 0xff);
            return v;
        }
        String s = field(h, off, len).strip();
        return s.isEmpty() ? 0 : Long.parseLong(s, 8);
    }

    private static boolean readFully(InputStream in, byte[] buf) throws IOException {
        int n = 0;
        while (n < buf.length) {
            int r = in.read(buf, n, buf.length - n);
            if (r < 0) {
                if (n == 0) return false;
                throw new EOFException("truncated tar header");
            }
            n += r;
        }
        return true;
    }

    private static byte[] readData(InputStream in, long size) throws IOException {
        if (size > 1 << 20) throw new IOException("tar extended header too large");
        byte[] data = new byte[(int) size];
        if (size > 0 && !readFully(in, data)) throw new EOFException("truncated tar entry");
        skip(in, pad(size));
        return data;
    }

    private static void copy(InputStream in, OutputStream out, long size) throws IOException {
        byte[] buf = new byte[65536];
        long left = size;
        while (left > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (r < 0) throw new EOFException("truncated tar entry");
            out.write(buf, 0, r);
            left -= r;
        }
    }

    private static void skip(InputStream in, long n) throws IOException {
        copy(in, OutputStream.nullOutputStream(), n);
    }

    /** Run on the host, copy the resulting session here; returns {session, remote JSON}. */
    public static Object[] remoteSession(String host, List<String> args, SessionStore store, String remoteCommand) throws IOException {
        JsonNode data = runRemote(host, args, remoteCommand, Duration.ofHours(2));
        String folder = data.path("folder").asText("");
        if (folder.isEmpty()) throw new IllegalArgumentException("The remote command did not produce a session.");
        return new Object[]{fetch(host, folder, store), data};
    }

    /** Sessions on the host, with the folder each one lives in. */
    public static JsonNode listRemote(String host, String remoteCommand) {
        JsonNode data = runRemote(host, List.of("sessions"), remoteCommand, Duration.ofSeconds(120));
        return data.has("sessions") ? data.get("sessions") : Json.array();
    }

    public static Session fetchById(String host, String sessionId, SessionStore store, String remoteCommand) throws IOException {
        JsonNode data = runRemote(host, List.of("sessions"), remoteCommand, Duration.ofSeconds(120));
        String folder = data.path("folder").asText("");
        if (folder.isEmpty()) throw new IllegalArgumentException("The remote tornado-perf is too old to report its sessions folder.");
        return fetch(host, folder.replaceAll("/+$", "") + "/" + sessionId, store);
    }
}
