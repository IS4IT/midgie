/*
 * Copyright (c) 2026 IS4IT
 *
 * SPDX-License-Identifier: EUPL-1.2
 */
package de.is4it.midpoint.diff;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.xml.namespace.QName;

import com.evolveum.midpoint.prism.PrismContext;
import com.evolveum.midpoint.schema.MidPointPrismContextFactory;
import com.evolveum.midpoint.xml.ns._public.common.api_types_3.ObjectListType;
import com.evolveum.midpoint.xml.ns._public.common.common_3.ObjectType;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code midgie pull} against a stub server: what it changes in the tree's files, and what {@code --import}
 * adds to the tree.
 */
class PullCliTest {

    private static final String NS = "http://midpoint.evolveum.com/xml/ns/public/common/common-3";
    private static final String NS_API = "http://midpoint.evolveum.com/xml/ns/public/common/api_types_3";
    private static final String OID = "cccccccc-0000-0000-0f00-00000000a001";
    private static final String OTHER_OID = "cccccccc-0000-0000-0f00-00000000a002";

    private static PrismContext prismContext;

    private HttpServer server;
    private String host;
    /** The roles the server holds, by OID. */
    private final Map<String, String> roles = new ConcurrentHashMap<>();
    private String stdout = "";
    private String stderr = "";

    @BeforeAll
    static void bootstrapPrism() throws Exception {
        prismContext = new MidPointPrismContextFactory().createInitializedPrismContext();
    }

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/midpoint/ws/rest/roles", this::handle);
        // What an OID is, is asked over every object; the stub holds roles only.
        server.createContext("/midpoint/ws/rest/objects", this::handle);
        // No midgie-state table: the server does not track any tree.
        server.createContext("/midpoint/ws/rest/lookupTables",
                exchange -> respond(exchange, 200, objectList(List.of())));
        server.start();
        host = "http://127.0.0.1:" + server.getAddress().getPort() + "/midpoint";
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void theWorkingDirectoryItselfIsShownWholeNotAsNothing() {
        // Relative to itself the working directory is "", which made the note on a part-of-the-tree import
        // read "part of the tree in , so" when the tree's root was where midgie ran.
        java.io.File cwd = new java.io.File(System.getProperty("user.dir"));
        assertEquals(cwd.getAbsoluteFile().toPath().normalize().toString(), PullCommand.shown(cwd));
        assertEquals("src", PullCommand.shown(new java.io.File(cwd, "src")));
    }

    @Test
    void aPlainPullCreatesNothingAndSaysWhatImportWouldBring(@TempDir Path dir) throws Exception {
        roles.put(OID, role(OID, "Pulled Role", "<description>curated</description>"
                + "<documentation>server only</documentation>"));
        String original = role(OID, "Pulled Role", "<description>curated</description>");
        Path file = write(dir, "tree/roles/a.xml", original);

        assertEquals(0, pull(dir.resolve("tree")), stderr);

        assertEquals(original, Files.readString(file));
        assertEquals(List.of("roles"), names(dir.resolve("tree")), "no file is created");
        assertTrue(stderr.contains("holds more of 1 object(s)") && stderr.contains("--import"), stderr);
        assertTrue(stderr.contains("wrote 0 file(s); 1 object(s) unchanged"), stderr);
    }

    @Test
    void importWritesWhatNoFileDeclaresIntoTheObjectsOwnFile(@TempDir Path dir) throws Exception {
        roles.put(OID, role(OID, "Pulled Role", "<description>curated</description>"
                + "<documentation>server only</documentation><subtype>x</subtype>"));
        Path tree = write(dir, "tree/roles/a.xml", role(OID, "Pulled Role", "<description>curated</description>"))
                .getParent().getParent();
        Path imported = tree.resolve("imported");

        assertEquals(0, pull(tree, "--import", "--import-dir", imported.toString()), stderr);

        Path file = imported.resolve("RoleType/Pulled Role." + OID + ".xml");
        String text = Files.readString(file);
        assertTrue(text.contains("<documentation>server only</documentation>") && text.contains("<subtype>x</subtype>"),
                text);
        assertFalse(text.contains("curated"), "the tree's own file declares it: " + text);
        assertTrue(stderr.contains("added") && stderr.contains("wrote 1 file(s), 1 of them new"), stderr);

        assertEquals(0, pull(tree, "--import", "--import-dir", imported.toString()), stderr);
        assertEquals(text, Files.readString(file), "the tree declares all of it now");
        assertTrue(stderr.contains("wrote 0 file(s); 1 object(s) unchanged"), stderr);
    }

    @Test
    void aDryRunShowsTheChangeWritesNothingAndExitsOne(@TempDir Path dir) throws Exception {
        roles.put(OID, role(OID, "Pulled Role", "<documentation>server only</documentation>"));
        Path tree = write(dir, "tree/roles/a.xml", role(OID, "Pulled Role", "")).getParent().getParent();
        Path imported = dir.resolve("imported");

        assertEquals(1, pull(tree, "--import", "--import-dir", imported.toString(), "--dry-run"), stderr);

        assertFalse(Files.exists(imported), "nothing is written");
        assertTrue(stdout.contains("RoleType/Pulled Role." + OID + ".xml\n") && stdout.contains("+++ ")
                && stdout.contains("server only"), stdout);
        assertTrue(stderr.contains("would add"), stderr);
    }

    @Test
    void anObjectTheTreeHasNoFileForIsImportedAndStaysWhenItGoesFromTheServer(@TempDir Path dir) throws Exception {
        roles.put(OID, role(OID, "Pulled Role", ""));
        roles.put(OTHER_OID, role(OTHER_OID, "Server Role", "<description>server only</description>"));
        Path tree = write(dir, "tree/roles/a.xml", role(OID, "Pulled Role", "")).getParent().getParent();
        Path imported = tree.resolve("imported");

        assertEquals(0, pull(tree, "--import", "--import-dir", imported.toString()), stderr);

        Path other = imported.resolve("RoleType/Server Role." + OTHER_OID + ".xml");
        assertTrue(Files.readString(other).contains("server only"));
        assertTrue(stderr.contains("not in the tree yet"), stderr);
        assertFalse(Files.exists(imported.resolve("RoleType/Pulled Role." + OID + ".xml")),
                "the tree's file declares all there is of that role");

        roles.remove(OTHER_OID);
        assertEquals(0, pull(tree, "--import", "--import-dir", imported.toString()), stderr);

        assertTrue(Files.exists(other), "deleted there, or not deployed yet: pull cannot tell, and keeps the file");
        assertTrue(stderr.contains("Server Role") && stderr.contains("is not on the server"), stderr);
    }

    @Test
    void aSecondImportAddsToTheFileThatIsThere(@TempDir Path dir) throws Exception {
        roles.put(OID, role(OID, "Pulled Role", "<description>curated</description>"
                + "<documentation>server only</documentation>"));
        Path tree = write(dir, "tree/roles/a.xml", role(OID, "Pulled Role", "<description>curated</description>"))
                .getParent().getParent();
        gitCommit(tree);
        assertEquals(0, pull(tree, "--import"), stderr);
        Path file = tree.resolve("imported/RoleType/Pulled Role." + OID + ".xml");
        String first = Files.readString(file);
        gitCommit(tree);

        roles.put(OID, role(OID, "Pulled Role", "<description>curated</description>"
                + "<documentation>server only</documentation><subtype>x</subtype>" + inducement("new on the server")));
        assertEquals(0, pull(tree, "--import"), stderr);

        String second = Files.readString(file);
        assertTrue(second.contains("    <subtype>x</subtype>\n") && second.contains("new on the server"), second);
        assertEquals(first, second.replaceAll("(?s)    <subtype>.*</inducement>\n", ""),
                "what the file held stays as it was");
        assertTrue(stderr.contains("updated") && stderr.contains("added subtype, inducement"), stderr);
        assertEquals(List.of("a.xml"), names(tree.resolve("roles")));
    }

    @Test
    void aMovedImportFileIsUpdatedWhereItLiesAndWhatIsNewGoesToAFreshOne(@TempDir Path dir) throws Exception {
        roles.put(OID, role(OID, "Pulled Role", "<description>curated</description>"
                + "<documentation>server only</documentation>"));
        Path tree = write(dir, "tree/roles/a.xml", role(OID, "Pulled Role", "<description>curated</description>"))
                .getParent().getParent();
        gitCommit(tree);
        assertEquals(0, pull(tree, "--import"), stderr);
        Path file = tree.resolve("imported/RoleType/Pulled Role." + OID + ".xml");
        Path moved = tree.resolve("roles/a-more.xml");
        Files.move(file, moved);
        gitCommit(tree);

        roles.put(OID, role(OID, "Pulled Role", "<description>curated</description>"
                + "<documentation>changed since</documentation><subtype>x</subtype>"));
        assertEquals(0, pull(tree, "--import"), stderr);

        assertTrue(Files.readString(moved).contains("<documentation>changed since</documentation>"));
        assertFalse(Files.readString(moved).contains("subtype"), "a file takes no new items once it has moved");
        String fresh = Files.readString(file);
        assertTrue(fresh.contains("<subtype>x</subtype>") && !fresh.contains("documentation"), fresh);
    }

    @Test
    void onPartOfTheTreeImportCompletesItsObjectsAndLooksForNoNewOnes(@TempDir Path dir) throws Exception {
        roles.put(OID, role(OID, "Pulled Role", "<description>curated</description>"
                + "<documentation>declared elsewhere</documentation><subtype>x</subtype>"));
        roles.put(OTHER_OID, role(OTHER_OID, "Server Role", ""));
        Path tree = write(dir, "tree/roles/a.xml", role(OID, "Pulled Role", "<description>curated</description>"))
                .getParent().getParent();
        String elsewhere = role(OID, "Pulled Role", "<documentation>as deployed</documentation>");
        Path other = write(dir, "tree/docs/a.xml", elsewhere);
        gitCommit(tree);

        assertEquals(0, pull(tree.resolve("roles"), "--import"), stderr);

        String text = Files.readString(tree.resolve("imported/RoleType/Pulled Role." + OID + ".xml"));
        assertTrue(text.contains("<subtype>x</subtype>") && !text.contains("documentation"),
                "a file outside the run declares the documentation: " + text);
        assertEquals(elsewhere, Files.readString(other), "a file outside the run is read, not edited");
        assertEquals(List.of("Pulled Role." + OID + ".xml"), names(tree.resolve("imported/RoleType")));
        assertTrue(stderr.contains("part of the tree") && stderr.contains("a file outside this run"), stderr);
    }

    @Test
    void anImportNoRuleKeepsAnObjectThePartOfItTheTreeDeclares(@TempDir Path dir) throws Exception {
        roles.put(OID, role(OID, "Pulled Role", "<documentation>server only</documentation>"));
        roles.put(OTHER_OID, role(OTHER_OID, "Server Role", ""));
        Path tree = write(dir, "tree/roles/a.xml", role(OID, "Pulled Role", "")).getParent().getParent();
        Path policy = write(dir, "midgie.policy", "RoleType/*  import=no\n");
        Path imported = dir.resolve("imported");

        assertEquals(0, pull(tree, "--import", "--import-dir", imported.toString(), "--policy", policy.toString()),
                stderr);

        assertFalse(Files.exists(imported), stderr);
        assertFalse(stderr.contains("holds more"), stderr);
    }

    @Test
    void anObjectNamedLikeAFileTheServerDoesNotHoldIsNotImportedBesideIt(@TempDir Path dir) throws Exception {
        roles.put(OTHER_OID, role(OTHER_OID, "Pulled Role", ""));
        Path tree = write(dir, "tree/roles/a.xml", role(OID, "Pulled Role", "")).getParent().getParent();
        Path imported = dir.resolve("imported");

        assertEquals(0, pull(tree, "--import", "--import-dir", imported.toString()), stderr);

        assertFalse(Files.exists(imported), stderr);
        assertTrue(stderr.contains("is not imported") && stderr.contains(OTHER_OID), stderr);
    }

    @Test
    void aProfileNamesWhatToPullAndAnotherProfilesFolderIsNotItsBusiness(@TempDir Path dir) throws Exception {
        roles.put(OID, role(OID, "Pulled Role", "<description>shared</description><subtype>dev</subtype>"
                + "<documentation>server only</documentation>"));
        roles.put(OTHER_OID, role(OTHER_OID, "Server Role", ""));
        Path tree = write(dir, "tree/common/a.xml", role(OID, "Pulled Role", "<description>shared</description>"))
                .getParent().getParent();
        write(dir, "tree/stages/dev/a.xml", role(OID, "Pulled Role", "<subtype>dev</subtype>"));
        String prod = role(OID, "Pulled Role", "<subtype>prod</subtype>");
        Path prodFile = write(dir, "tree/stages/prod/a.xml", prod);
        gitCommit(tree);
        Path config = write(dir, "midgie.properties", "profiles = dev, prod\n"
                + "dev.sources = " + tree.resolve("common") + ", " + tree.resolve("stages/dev") + "\n"
                + "prod.sources = " + tree.resolve("common") + ", " + tree.resolve("stages/prod") + "\n");
        System.setProperty(ConfigDefaults.PATH_PROPERTY, config.toString());
        try {
            assertEquals(0, run(List.of("pull", "--profile", "dev", "--import", "--url", host, "-u", "administrator",
                    "--password", "x", "--no-live-schema")), stderr);
        } finally {
            System.clearProperty(ConfigDefaults.PATH_PROPERTY);
        }

        String text = Files.readString(tree.resolve("imported/RoleType/Pulled Role." + OID + ".xml"));
        assertTrue(text.contains("server only") && !text.contains("subtype"), text);
        assertTrue(Files.exists(tree.resolve("imported/RoleType/Server Role." + OTHER_OID + ".xml")),
                "prod's folder is not part of dev's tree, so the run is the whole of it: " + stderr);
        assertEquals(prod, Files.readString(prodFile));
    }

    @Test
    void purgeDeletesNothingUnlessTheRunMayDeleteFiles(@TempDir Path dir) throws Exception {
        // The role is gone from the server. Its file goes only on a run over the whole tree, with nothing
        // uncommitted, against a server that tracks the tree: each of the three is refused here in turn.
        String original = role(OID, "Pulled Role", "");
        Path file = write(dir, "tree/roles/a.xml", original);
        Path tree = dir.resolve("tree");

        assertEquals(2, pull(tree, "--purge"), stderr);
        assertTrue(stderr.contains("--purge deletes nothing here") && stderr.contains("root"), stderr);

        write(dir, "tree/other/b.xml", role(OTHER_OID, "Other Role", ""));
        gitCommit(tree);
        assertEquals(2, pull(tree.resolve("roles"), "--purge"), stderr);
        assertTrue(stderr.contains("part of the tree"), stderr);

        Files.writeString(tree.resolve("other/b.xml"), role(OTHER_OID, "Other Role", "<description>x</description>"));
        assertEquals(2, pull(tree, "--purge"), stderr);
        assertTrue(stderr.contains("uncommitted changes"), stderr);

        gitCommit(tree);
        assertEquals(2, pull(tree, "--purge"), stderr);
        assertTrue(stderr.contains("does not track this tree"), stderr);

        assertEquals(original, Files.readString(file));
    }

    @Test
    void anObjectTheTreeRefersToIsImportedWhereThePolicySaysIfReferenced(@TempDir Path dir) throws Exception {
        String third = "cccccccc-0000-0000-0f00-00000000a003";
        String fourth = "cccccccc-0000-0000-0f00-00000000a004";
        String induces = "<inducement><targetRef oid=\"%s\" type=\"RoleType\"/></inducement>";
        roles.put(OID, role(OID, "Pulled Role", induces.formatted(OTHER_OID)));
        roles.put(OTHER_OID, role(OTHER_OID, "Induced Role", induces.formatted(third)));
        roles.put(third, role(third, "Induced By The Induced", ""));
        roles.put(fourth, role(fourth, "Nobody Refers To It", ""));
        Path tree = write(dir, "tree/roles/a.xml", role(OID, "Pulled Role", induces.formatted(OTHER_OID)))
                .getParent().getParent();
        Path policy = write(dir, "midgie.policy", "RoleType/*  import=if-referenced\n");
        Path imported = tree.resolve("imported");

        assertEquals(0, pull(tree, "--import", "--import-dir", imported.toString(), "--policy", policy.toString()),
                stderr);

        assertEquals(List.of("Induced By The Induced." + third + ".xml", "Induced Role." + OTHER_OID + ".xml"),
                names(imported.resolve("RoleType")), "what the tree needs, and what that needs in turn: " + stderr);
        assertTrue(stderr.contains("referenced by RoleType/Pulled Role")
                && stderr.contains("referenced by RoleType/Induced Role"), stderr);
    }

    @Test
    void withoutATreeRootImportNeedsToBeToldWhereTo(@TempDir Path dir) throws Exception {
        Path tree = write(dir, "tree/roles/a.xml", role(OID, "Pulled Role", "")).getParent().getParent();

        assertEquals(2, pull(tree, "--import"), stderr);

        assertTrue(stderr.contains("--import-dir"), stderr);
    }

    @Test
    void aConflictLeavesTheFilesAsTheyWereAndExitsTwo(@TempDir Path dir) throws Exception {
        // One keyless entry, edited on the server: nothing pairs the file's version with the server's.
        roles.put(OID, role(OID, "Pulled Role", inducement("new") + "<subtype>x</subtype>"));
        String original = role(OID, "Pulled Role", inducement("old"));
        Path file = write(dir, "tree/roles/a.xml", original);
        Path imported = dir.resolve("imported");

        assertEquals(2, pull(dir.resolve("tree"), "--import", "--import-dir", imported.toString()), stderr);

        assertEquals(original, Files.readString(file));
        assertFalse(Files.exists(imported), "nothing of the object is written");
        assertTrue(stderr.contains("inducement") && stderr.contains("left as they are"), stderr);
    }

    @Test
    void aFileTakesTheServersValueForWhatItDeclares(@TempDir Path dir) throws Exception {
        roles.put(OID, role(OID, "Pulled Role", "<description>changed on the server</description>"
                + "<documentation>server only</documentation>"));
        Path file = write(dir, "tree/roles/a.xml", """
                <!-- curated by hand -->
                <role xmlns="%s" oid="%s">
                    <name>Pulled Role</name>
                    <description>as deployed</description>
                </role>
                """.formatted(NS, OID));
        gitCommit(dir.resolve("tree"));

        assertEquals(0, pull(file.getParent()), stderr);

        assertEquals("""
                <!-- curated by hand -->
                <role xmlns="%s" oid="%s">
                    <name>Pulled Role</name>
                    <description>changed on the server</description>
                </role>
                """.formatted(NS, OID), Files.readString(file));
        assertEquals(List.of("roles"), names(dir.resolve("tree")), "nothing is added without --import");
        assertTrue(stderr.contains("changed description"), stderr);
    }

    @Test
    void aFileWithChangesOfItsOwnIsNotTouched(@TempDir Path dir) throws Exception {
        roles.put(OID, role(OID, "Pulled Role", "<description>changed on the server</description>"));
        Path file = write(dir, "tree/roles/a.xml", role(OID, "Pulled Role", "<description>as deployed</description>"));
        gitCommit(dir.resolve("tree"));
        String uncommitted = role(OID, "Pulled Role", "<description>edited, not committed</description>");
        Files.writeString(file, uncommitted);

        assertEquals(2, pull(file.getParent()), stderr);

        assertEquals(uncommitted, Files.readString(file));
        assertTrue(stderr.contains("not committed"), stderr);
    }

    @Test
    void aFileOutsideGitIsNotTouched(@TempDir Path dir) throws Exception {
        roles.put(OID, role(OID, "Pulled Role", "<description>changed on the server</description>"));
        String original = role(OID, "Pulled Role", "<description>as deployed</description>");
        Path file = write(dir, "tree/roles/a.xml", original);

        assertEquals(2, pull(file.getParent()), stderr);

        assertEquals(original, Files.readString(file));
        assertTrue(stderr.contains("not in a git repository"), stderr);
    }

    // --- helpers ---

    private static void gitCommit(Path repo) throws Exception {
        for (List<String> command : List.of(List.of("git", "init", "-q", "."), List.of("git", "add", "-A"),
                List.of("git", "-c", "user.name=t", "-c", "user.email=t@example.org", "commit", "-q", "-m", "tree"))) {
            Process process = new ProcessBuilder(command).directory(repo.toFile()).redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            org.junit.jupiter.api.Assumptions.assumeTrue(process.waitFor() == 0, "git not available: " + command);
        }
    }

    private int pull(Path tree, String... extra) {
        List<String> args = new ArrayList<>(List.of("pull", tree.toString(), "--url", host, "-u", "administrator",
                "--password", "x", "--no-live-schema"));
        args.addAll(List.of(extra));
        return run(args);
    }

    /** The visible entries of {@code folder}, sorted. */
    private static List<String> names(Path folder) throws IOException {
        try (java.util.stream.Stream<Path> entries = Files.list(folder)) {
            return entries.map(entry -> entry.getFileName().toString()).filter(name -> !name.startsWith("."))
                    .sorted().toList();
        }
    }

    private int run(List<String> args) {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            String[] argv = args.toArray(new String[0]);
            return Main.commandLine(argv).execute(argv);
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
            stdout = out.toString(StandardCharsets.UTF_8);
            stderr = err.toString(StandardCharsets.UTF_8);
        }
    }

    private static String inducement(String description) {
        return "<inducement><description>" + description + "</description>"
                + "<targetRef oid=\"cccccccc-0000-0000-0f00-00000000a0ff\" type=\"RoleType\"/></inducement>";
    }

    private static String role(String oid, String name, String body) {
        return "<role xmlns=\"" + NS + "\" oid=\"" + oid + "\"><name>" + name + "</name>" + body + "</role>";
    }

    private static Path write(Path dir, String relative, String content) throws IOException {
        Path file = dir.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    /**
     * Search answers with the roles the query names by OID (a lookup by OID), or with every role (a listing). The
     * query is not parsed: an OID in it is enough to tell the two apart.
     */
    private void handle(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if ("POST".equals(exchange.getRequestMethod()) && exchange.getRequestURI().getPath().endsWith("/search")) {
            List<String> matches = new ArrayList<>();
            boolean byOid = false;
            for (Map.Entry<String, String> role : roles.entrySet()) {
                if (body.contains(role.getKey())) {
                    matches.add(role.getValue());
                    byOid = true;
                }
            }
            if (!byOid && !body.contains("inOid")) {
                matches.addAll(roles.values());
            }
            respond(exchange, 200, objectList(matches));
        } else {
            respond(exchange, 404, "");
        }
    }

    private static String objectList(List<String> objects) throws IOException {
        try {
            ObjectListType list = new ObjectListType();
            for (String object : objects) {
                list.getObject().add((ObjectType) prismContext.parseObject(object).asObjectable());
            }
            return prismContext.xmlSerializer().serializeRealValue(list, new QName(NS_API, "objectList"));
        } catch (Exception e) {
            throw new IOException("stub could not build the search response", e);
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0) {
            exchange.sendResponseHeaders(status, -1);
        } else {
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }
}
