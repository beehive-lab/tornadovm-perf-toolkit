// SPDX-License-Identifier: Apache-2.0
package uk.ac.manchester.tornado.perf.core;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProjectsTest {
    @TempDir
    Path tmp;

    @Test
    void aRunnableJarGivesItsMainClass() throws Exception {
        Path jar = tmp.resolve("demo.jar");
        Manifest m = new Manifest();
        m.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        m.getMainAttributes().put(Attributes.Name.MAIN_CLASS, "demo.Main");
        try (OutputStream out = Files.newOutputStream(jar); JarOutputStream j = new JarOutputStream(out, m)) {
            j.flush();
        }
        ObjectNode p = Projects.detect(jar, false);
        assertEquals("jar", p.get("source").asText());
        assertEquals("jar", p.get("config").get("mode").asText());
        assertEquals(List.of("demo.Main"), Json.strings(p.get("main_classes")));
    }

    @Test
    void aMavenProjectAndAClassesFolder() throws Exception {
        Path maven = Files.createDirectories(tmp.resolve("app/src/main/java/com/example"));
        Files.writeString(tmp.resolve("app/pom.xml"), "<project/>");
        Files.writeString(maven.resolve("Main.java"), "package com.example;\npublic class Main { public static void main(String[] a) {} }");
        ObjectNode p = Projects.detect(tmp.resolve("app"), false);
        assertEquals("maven", p.get("source").asText());
        assertEquals("com.example.Main", p.get("config").get("main_class").asText());
        assertTrue(p.get("config").get("classpath").asText().endsWith(Path.of("target", "classes").toString()));
        Path classes = Files.createDirectories(tmp.resolve("out/classes"));
        Files.createDirectories(tmp.resolve("out/lib"));
        ObjectNode c = Projects.detect(classes, false);
        assertEquals("classes", c.get("source").asText());
        assertTrue(c.get("config").get("classpath").asText().contains("lib" + java.io.File.separator + "*"));
    }

    @Test
    void storeReadsPythonFilesAndUpgradesTheOldExample() throws Exception {
        Projects store = new Projects(tmp.resolve("projects"));
        Path folder = Files.createDirectories(tmp.resolve("examples/matmul/classes")).getParent();
        Files.writeString(folder.resolve("MatMul.java"), "public class MatMul {}");
        // written by earlier versions, before the example ran the .java file
        Files.writeString(tmp.resolve("projects/matmul-example-abc123.json"), "{\"id\": \"matmul-example-abc123\", \"name\": \"MatMul example\", "
                + "\"source\": \"manual\", \"folder\": " + Json.compact(folder.toString()) + ", \"created\": \"2026-12-01T10:00:00+00:00\", "
                + "\"config\": {\"mode\": \"classpath\", \"classpath\": " + Json.compact(folder.resolve("classes").toString())
                + ", \"main_class\": \"MatMul\"}, \"main_classes\": [\"MatMul\"], \"known_tasks\": [], \"notes\": []}");
        ObjectNode old = store.get("matmul-example-abc123");
        assertEquals("file", old.get("config").get("mode").asText());
        assertEquals(folder.resolve("MatMul.java").toString(), old.get("config").get("java_file").asText());
        ObjectNode mine = store.save(Projects.detect(Files.createDirectories(tmp.resolve("mine")), false));
        assertTrue(mine.get("id").asText().startsWith("mine-"));
        assertEquals(mine.get("id").asText(), mine.get("config").get("project").asText());
        assertTrue(mine.get("created").asText().endsWith("+00:00"));
        assertEquals(2, store.list().size());
        store.delete(mine.get("id").asText());
        assertEquals(1, store.list().size());
    }

    @Test
    void finishedRunsTeachTaskNames() throws Exception {
        Projects store = new Projects(tmp.resolve("projects"));
        ObjectNode p = store.save(Projects.detect(Files.createDirectories(tmp.resolve("p")), false));
        SessionStore sessions = new SessionStore(tmp.resolve("sessions"));
        Session s = sessions.create("run", "run", Session.COMPLETED);
        s.summaries().putObject("tornado-profiler").putArray("kernels").addObject().put("name", "s0.t0");
        s.json().put("project", p.get("id").asText());
        sessions.save(s);
        store.learnTasks(p.get("id").asText(), s);
        assertEquals(List.of("s0.t0"), Json.strings(store.get(p.get("id").asText()).get("known_tasks")));
        assertEquals(1, store.history(p.get("id").asText(), sessions).size());
    }
}
