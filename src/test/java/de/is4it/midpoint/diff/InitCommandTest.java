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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@code init} against a stub server: creating the {@code midgie-state} object, its idempotence,
 * and — the contract that spans two classes — that the policy file {@code --write-policy} generates is one
 * {@link Policy#load} accepts.
 */
class InitCommandTest {

    private static final String NS = "http://midpoint.evolveum.com/xml/ns/public/common/common-3";

    private HttpServer server;
    private String url;

    /** Requests the stub received, so a test can assert what init did rather than only what it printed. */
    private final List<String> requests = new ArrayList<>();

    /** Whether the state object already exists (drives the search response). */
    private volatile boolean stateExists;

    /** Objects the stub holds, by REST type; a search returns those whose oid or name the query mentions. */
    private final java.util.Map<String, List<String>> live = new java.util.concurrent.ConcurrentHashMap<>();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/midpoint/ws/rest", this::handle);
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort() + "/midpoint";
        requests.clear();
        live.clear();
        stateExists = false;
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void createStateCreatesTheStateObjectAndIsIdempotent(@TempDir Path dir) {
        Result created = run("init", "--create-state", "--url", url, "-u", "administrator", "--password", "s3cret");

        assertEquals(0, created.exit, created.err);
        assertTrue(requests.contains("POST /midpoint/ws/rest/lookupTables"),
                "the state object must be created: " + requests);
        assertTrue(created.out.contains(SyncState.TABLE_NAME), created.out);

        stateExists = true;
        requests.clear();
        Result again = run("init", "--create-state", "--url", url, "-u", "administrator", "--password", "s3cret");

        assertEquals(0, again.exit, again.err);
        assertFalse(requests.contains("POST /midpoint/ws/rest/lookupTables"),
                "a second init must change nothing: " + requests);
        assertTrue(again.out.contains("already exists"), again.out);
    }

    @Test
    void initWithoutAStepPrintsHelpAndChangesNothing() {
        // Every step writes something. Creating the state object because no flag was given would put an
        // object on someone's server for a command they may only have been reading the help of — and a
        // pipeline whose '--create-state' went missing must fail rather than pass having done nothing.
        Result result = run("init", "--url", url, "-u", "administrator", "--password", "s3cret");

        assertEquals(2, result.exit, result.out);
        assertTrue(requests.isEmpty(), "the server must not be touched: " + requests);
        assertTrue(result.err.contains("--create-state"), result.err);
        assertTrue(result.err.contains("Usage:"), "the help must be printed: " + result.err);
    }

    @Test
    void writingAPolicyDoesNotCreateTheStateObject(@TempDir Path dir) throws Exception {
        // The two steps are independent: seeding a policy file says nothing about wanting a server opted
        // into tracking.
        Path tree = Files.createDirectories(dir.resolve("config"));
        Files.writeString(tree.resolve("resource.xml"), resource("Prod"), StandardCharsets.UTF_8);

        Result result = run("init", tree.toString(), "--url", url, "-u", "administrator", "--password", "s3cret",
                "--write-policy", dir.resolve("midgie.policy").toString());

        assertEquals(0, result.exit, result.err);
        assertTrue(Files.exists(dir.resolve("midgie.policy")), "the policy file must be written");
        assertFalse(requests.contains("POST /midpoint/ws/rest/lookupTables"),
                "no state object without --create-state: " + requests);
    }

    @Test
    void theSeededPolicyIsOneThatPolicyLoadAccepts(@TempDir Path dir) throws Exception {
        // The round trip is the point: init tells the operator to pass the file to 'deploy --policy', so a
        // file it writes and midgie then rejects would break the command line midgie itself suggested.
        // Object names here carry the characters the selector grammar gives its own meaning to.
        Path tree = Files.createDirectories(dir.resolve("config"));
        Files.writeString(tree.resolve("org.xml"), org("ou=people"), StandardCharsets.UTF_8);
        Files.writeString(tree.resolve("resource.xml"), resource("Prod / LDAP *"), StandardCharsets.UTF_8);
        serve("resources", liveResource("Prod / LDAP *"));
        Path policy = dir.resolve("midgie.policy");

        Result result = run("init", tree.toString(), "--url", url, "-u", "administrator", "--password", "s3cret",
                "--write-policy", policy.toString());

        assertEquals(0, result.exit, result.err);
        assertTrue(Files.exists(policy), "the policy file must be written");
        String content = Files.readString(policy, StandardCharsets.UTF_8);
        // Untracked, so deploy replaces — and would delete the object type only the server holds. The
        // suggestion is the rule that keeps it, active, and says why.
        assertTrue(content.contains("\nResourceType/Prod \\/ LDAP \\*/schemaHandling/objectType  multivalue=merge\n"),
                "a list whose live copy holds more is suggested:\n" + content);
        assertTrue(content.contains("1 live value(s) at schemaHandling/objectType not in the tree"), content);

        Policy loaded = Policy.load(policy.toFile());
        StrategyOptions.Resolved resolved = loaded.resolveFor("ResourceType", "Prod / LDAP *",
                resourceOid("Prod / LDAP *"), baseline());
        assertTrue(resolved.multiValue.isMerge(
                        com.evolveum.midpoint.prism.path.ItemPath.fromString("schemaHandling/objectType")),
                "and the rule applies to the object it was written for:\n" + content);

        // The seeded file must not pin equivalence. '--equivalence auto' already matches by natural key
        // per container, from the same evidence this file was seeded from; an object-wide
        // 'equivalence=natural-keys' line here would widen that to containers whose key nothing fills in.
        assertFalse(content.lines().anyMatch(l -> !l.startsWith("#") && l.contains("equivalence=")),
                "the seeded policy must leave equivalence to the auto default:\n" + content);
        assertTrue(resolved.equivalence.isAuto(),
                "so an object it names still resolves to auto:\n" + content);

        // And every example, uncommented, is a rule midgie accepts — including one built from the quoted
        // name of the tree's first object.
        assertTrue(content.contains("#\"OrgType/ou=people\"  scope=full"), content);
        Files.writeString(policy, content.replaceAll("(?m)^#(?=[^\\s#-])", ""), StandardCharsets.UTF_8);
        Policy.load(policy.toFile());
    }

    @Test
    void onATrackedTreeTheListSuggestionIsACommentedReplace(@TempDir Path dir) throws Exception {
        // Tracked, deploy merges and keeps what only the server holds; the open question is the opposite one
        // — whether the tree should own the list — and adopting that deletes, so it is written as a comment.
        Path tree = Files.createDirectories(dir.resolve("config"));
        Files.writeString(tree.resolve("resource.xml"), resource("Prod"), StandardCharsets.UTF_8);
        org.junit.jupiter.api.Assumptions.assumeTrue(gitInit(tree), "git not available");
        serve("resources", liveResource("Prod"));
        stateExists = true;
        Path policy = dir.resolve("midgie.policy");

        Result result = seedPolicy(tree, policy);

        assertEquals(0, result.exit, result.err);
        String content = Files.readString(policy, StandardCharsets.UTF_8);
        assertTrue(content.contains("tracked on the server, so deploy runs on merge"), content);
        assertTrue(content.contains("\n#ResourceType/Prod/schemaHandling/objectType  multivalue=replace\n"), content);
        java.util.Set<String> builtIns = Policy.builtInText().lines().collect(java.util.stream.Collectors.toSet());
        assertFalse(content.lines().anyMatch(line -> !line.startsWith("#") && !line.isBlank()
                        && !builtIns.contains(line)),
                "nothing active but the built-in rules, which apply anyway: the file changes no deploy until "
                        + "someone adopts a rule:\n" + content);
        assertTrue(result.out.contains("(commented out)"), result.out);
    }

    @Test
    void aListTheTreeFullyDeclaresGetsNoRule(@TempDir Path dir) throws Exception {
        Path tree = Files.createDirectories(dir.resolve("config"));
        Files.writeString(tree.resolve("resource.xml"), resource("Prod"), StandardCharsets.UTF_8);
        serve("resources", resource("Prod"));
        Path policy = dir.resolve("midgie.policy");

        Result result = seedPolicy(tree, policy);

        assertEquals(0, result.exit, result.err);
        String content = Files.readString(policy, StandardCharsets.UTF_8);
        assertTrue(content.contains("None: every list this tree declares matches the server's"), content);
        assertTrue(result.out.contains("the defaults cover this tree"), result.out);
    }

    @Test
    void writePropertiesNeedsNoServerAndProducesAFileMidgieAccepts(@TempDir Path dir) throws Exception {
        // It writes the file that holds the URL, so requiring a URL to write it would be a circle. And the
        // template is generated from the command model, so this is the guard that the model and the config
        // reader agree: every key it offers has to be one ConfigDefaults will take.
        Path template = dir.resolve("midgie.properties");

        Result result = run("init", "--write-properties", template.toString());

        assertEquals(0, result.exit, result.err);
        assertTrue(requests.isEmpty(), "no server was needed: " + requests);

        String written = Files.readString(template, StandardCharsets.UTF_8);
        assertTrue(written.contains("#url ="), written);
        // Each line carries what the option does when nobody sets it, so uncommenting one changes nothing
        // until its value is edited — and the template doubles as a record of the defaults.
        assertTrue(written.contains("#insecure = false"), "a flag's default comes from its field: " + written);
        assertTrue(written.contains("#scope = present"), written);
        assertTrue(written.contains("#timeout = 30"), written);
        assertFalse(written.contains("\n#yes = "), "a file may not waive the confirmation: " + written);
        assertFalse(written.contains("\n#prune = "), "nor offer a flag that is now the default: " + written);

        // Uncomment everything and hand it back: what midgie writes, midgie must read.
        Path uncommented = dir.resolve("uncommented.properties");
        Files.writeString(uncommented, uncomment(written), StandardCharsets.UTF_8);
        System.setProperty(ConfigDefaults.PATH_PROPERTY, uncommented.toString());
        try {
            ConfigDefaults.load(name -> null).validate(Main.commandLine());
        } finally {
            System.clearProperty(ConfigDefaults.PATH_PROPERTY);
        }
    }

    @Test
    void writingIntoATreeProducesTheAllowlistedTemplate(@TempDir Path dir) throws Exception {
        // Which template to write is decided by how midgie would READ the path, not by a flag: a file named
        // .midgie.properties outside $HOME is a tree file. Offering it keys a tree file may not set would
        // produce a template that errors the moment a line is uncommented.
        Path tree = Files.createDirectories(dir.resolve("config"));
        Path target = tree.resolve(".midgie.properties");

        Result result = run("init", "--write-properties", target.toString());
        assertEquals(0, result.exit, result.err);

        String written = Files.readString(target, StandardCharsets.UTF_8);
        assertTrue(written.contains("#rollback-plan ="), "the key a deployment most needs: " + written);
        assertTrue(written.contains("#scope = present"), written);
        assertTrue(written.contains("#policy ="), written);

        // The keys that decide where credentials go are omitted, not commented out -- a commented '#url ='
        // would break the uncomment-everything contract and read as an invitation besides.
        for (String forbidden : new String[] {"#url =", "#user =", "#password =", "#insecure =", "#cacert =",
                "#no-rollback-plan ="}) {
            assertFalse(written.contains(forbidden), forbidden + " must not be offered here:\n" + written);
        }
        // But the header still says they exist and where they belong, so nobody concludes they are gone.
        assertTrue(written.contains("NOT settable here"), written);
        assertTrue(written.contains("MIDPOINT_PASSWORD"), written);

        // Uncomment everything and load it AS a tree file: what midgie writes, midgie must read -- and this
        // is the guard that the template's filter and the allowlist it validates against stay one list.
        Path uncommented = tree.resolve(".midgie.properties.all");
        Files.writeString(uncommented, uncomment(written), StandardCharsets.UTF_8);
        ConfigDefaults.load(name -> null, dir.resolve("absent-site").toFile(),
                dir.resolve("absent-user").toFile(), uncommented.toFile()).validate(Main.commandLine());
    }

    @Test
    void aPlainlyNamedFileInATreeStillGetsTheFullTemplate(@TempDir Path dir) throws Exception {
        // midgie only reads '.midgie.properties' as a tree file, so a differently-named one in the same
        // folder is an ordinary config file and must not be stripped.
        Path target = Files.createDirectories(dir.resolve("config")).resolve("midgie.properties");

        Result result = run("init", "--write-properties", target.toString());

        assertEquals(0, result.exit, result.err);
        assertTrue(Files.readString(target, StandardCharsets.UTF_8).contains("#url ="),
                "only the tree-local name triggers the stripped template");
    }

    @Test
    void reRunningWritePolicyRefreshesOnlyTheMarkedBlock(@TempDir Path dir) throws Exception {
        // Blind appending degrades: a rule you narrowed no longer matches by text, so the broad one comes
        // back beside it, and a container dropped from the tree keeps its rule for ever. Replacing a
        // delimited block keeps the suggestions equal to what the tree implies now.
        Path tree = Files.createDirectories(dir.resolve("config"));
        Files.writeString(tree.resolve("resource.xml"), resource("Prod"), StandardCharsets.UTF_8);
        serve("resources", liveResource("Prod"), liveResource("Test"));
        Path policy = dir.resolve("midgie.policy");
        assertEquals(0, seedPolicy(tree, policy).exit);

        // Write a rule of your own above the block, and edit something inside it.
        String edited = "# mine\nResourceType/Prod/schemaHandling/objectType  multivalue=replace\n\n"
                + Files.readString(policy, StandardCharsets.UTF_8).replace("live value(s) at", "MY EDIT at");
        Files.writeString(policy, edited, StandardCharsets.UTF_8);

        // A second object appears in the tree; re-run.
        Files.writeString(tree.resolve("resource2.xml"), resource("Test"), StandardCharsets.UTF_8);
        Result again = seedPolicy(tree, policy);
        assertEquals(0, again.exit, again.err);

        String after = Files.readString(policy, StandardCharsets.UTF_8);
        assertTrue(after.contains("# mine"), "a rule outside the block survives:\n" + after);
        assertTrue(after.contains("ResourceType/Test"), "the new object is picked up:\n" + after);
        assertFalse(after.contains("MY EDIT"), "an edit inside the block is replaced, as the marker warns");
        assertEquals(1, countOf(after, "begin midgie suggestions"),
                "re-running must not stack a second block:\n" + after);
    }

    @Test
    void aRuleAboveTheBlockWinsTheTieAgainstTheGeneratedOne(@TempDir Path dir) throws Exception {
        // This is what makes the block go at the END: policy ties break to the earlier line, so what you
        // wrote beats what init suggests for the same selector. Asserted through Policy, not by reading
        // the file, because the ordering only matters if resolution actually honours it.
        Path tree = Files.createDirectories(dir.resolve("config"));
        Files.writeString(tree.resolve("resource.xml"), resource("Prod"), StandardCharsets.UTF_8);
        serve("resources", liveResource("Prod"));
        Path policy = dir.resolve("midgie.policy");
        assertEquals(0, seedPolicy(tree, policy).exit);
        assertTrue(Files.readString(policy, StandardCharsets.UTF_8).contains("objectType  multivalue=merge\n"),
                "the generated rule this test is about must be there");

        Files.writeString(policy, "ResourceType/Prod/schemaHandling/objectType  multivalue=replace\n\n"
                + Files.readString(policy, StandardCharsets.UTF_8), StandardCharsets.UTF_8);

        StrategyOptions.Resolved resolved = Policy.load(policy.toFile())
                .resolveFor("ResourceType", "Prod", resourceOid("Prod"), baseline());
        assertFalse(resolved.multiValue.isMerge(
                        com.evolveum.midpoint.prism.path.ItemPath.fromString("schemaHandling/objectType")),
                "the hand-written replace must beat the generated merge");
    }

    @Test
    void aFileWithNoMarkersGetsTheBlockAppended(@TempDir Path dir) throws Exception {
        // Migration: a policy written before the block existed must not be clobbered.
        Path tree = Files.createDirectories(dir.resolve("config"));
        Files.writeString(tree.resolve("resource.xml"), resource("Prod"), StandardCharsets.UTF_8);
        Path policy = dir.resolve("midgie.policy");
        Files.writeString(policy, "# hand-written, from before\nUserType/*  scope=full\n", StandardCharsets.UTF_8);

        Result result = seedPolicy(tree, policy);

        assertEquals(0, result.exit, result.err);
        String after = Files.readString(policy, StandardCharsets.UTF_8);
        assertTrue(after.startsWith("# hand-written, from before"), "the old content stays first:\n" + after);
        assertTrue(after.contains("begin midgie suggestions"), after);
        assertTrue(result.out.contains("Appended"), result.out);
    }

    @Test
    void aStartMarkerWithNoEndIsRefused(@TempDir Path dir) throws Exception {
        // Guessing where the generated section stops would either eat hand-written rules or duplicate the
        // block. Neither is recoverable by looking at the file afterwards, so refuse and say so.
        Path tree = Files.createDirectories(dir.resolve("config"));
        Files.writeString(tree.resolve("resource.xml"), resource("Prod"), StandardCharsets.UTF_8);
        Path policy = dir.resolve("midgie.policy");
        Files.writeString(policy, "# --- begin midgie suggestions — regenerated by 'init --write-policy'; "
                + "edits here are lost ---\nResourceType/X  scope=full\n", StandardCharsets.UTF_8);

        Result result = seedPolicy(tree, policy);

        assertEquals(2, result.exit, result.out);
        assertTrue(result.err.contains("no matching end marker"), result.err);
    }

    private Result seedPolicy(Path tree, Path policy) {
        return run("init", tree.toString(), "--url", url, "-u", "administrator", "--password", "s3cret",
                "--write-policy", policy.toString());
    }

    private static int countOf(String haystack, String needle) {
        int count = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + needle.length())) {
            count++;
        }
        return count;
    }

    @Test
    void aDirectoryTargetGetsTheNameMidgieWouldReadThere(@TempDir Path dir) throws Exception {
        // The point is not typing convenience: guessing 'midgie.properties' for a tree would write a file
        // midgie never reads, which is the failure this tool works hardest to avoid.
        Path tree = Files.createDirectories(dir.resolve("config"));

        Result result = run("init", "--write-properties", tree.toString());

        assertEquals(0, result.exit, result.err);
        assertTrue(Files.exists(tree.resolve(".midgie.properties")), "a tree gets the dotted, read-able name");
        assertTrue(Files.readString(tree.resolve(".midgie.properties"), StandardCharsets.UTF_8)
                .contains("NOT settable here"), "and therefore the tree-local template");
    }

    @Test
    void writingToStdoutLeavesThePayloadAloneOnStdout(@TempDir Path dir) {
        // '-' means the payload owns stdout, so the "Wrote ..." note has to move to stderr -- otherwise
        // 'init --write-properties - | diff - ~/.midgie.properties' compares a line midgie itself added.
        Result result = run("init", "--write-properties", "-");

        assertEquals(0, result.exit, result.err);
        assertTrue(result.out.startsWith("# midgie.properties"), "stdout is the template: " + result.out);
        assertFalse(result.out.contains("Wrote "), "no status line in the payload: " + result.out);
        assertTrue(result.err.contains("Wrote stdout"), "the note names stdout, not '-': " + result.err);
        assertFalse(Files.exists(Path.of("-")), "'-' must never become a file on disk");
    }

    @Test
    void aDirectoryTargetUsesTheConventionalNameForPolicyAndCacert(@TempDir Path dir) throws Exception {
        // --policy and --cacert take any path, so these names are a convenience rather than something
        // midgie derives; the test pins them so the help text and the behaviour cannot drift apart.
        Path tree = Files.createDirectories(dir.resolve("tree"));
        Files.writeString(tree.resolve("resource.xml"), resource("Prod"), StandardCharsets.UTF_8);

        Result result = run("init", tree.toString(), "--url", url, "-u", "administrator", "--password", "s3cret",
                "--write-policy", tree.toString());

        assertEquals(0, result.exit, result.err);
        assertTrue(Files.exists(tree.resolve(InitCommand.DEFAULT_POLICY_NAME)),
                "expected " + InitCommand.DEFAULT_POLICY_NAME + " in " + tree);
    }

    private static String uncomment(String template) {
        return template.lines()
                .filter(line -> line.matches("#[a-z][^ ]* =.*"))
                .map(line -> line.substring(1))
                .collect(java.util.stream.Collectors.joining("\n"));
    }

    @Test
    void writeCacertNeedsAUrlToFetchFrom(@TempDir Path dir) {
        Result result = run("init", "--write-cacert", dir.resolve("ca.pem").toString());

        assertEquals(2, result.exit, result.out);
        assertTrue(result.err.contains("--url"), result.err);
    }

    @Test
    void neitherNewFileIsEverOverwritten(@TempDir Path dir) throws Exception {
        for (String option : new String[] {"--write-properties", "--write-cacert"}) {
            Path existing = dir.resolve("mine" + option + ".txt");
            Files.writeString(existing, "mine\n", StandardCharsets.UTF_8);

            Result result = run("init", option, existing.toString(), "--url", url, "-u", "a", "--password", "b");

            assertEquals(2, result.exit, option + ": " + result.out);
            assertEquals("mine\n", Files.readString(existing, StandardCharsets.UTF_8), option);
            assertTrue(result.err.contains("refusing to overwrite"), result.err);
        }
    }

    @Test
    void aStepThatWouldBeRefusedLaterStopsTheRunBeforeAnyFileIsWritten(@TempDir Path dir) throws Exception {
        // The properties file was written first, and then --create-state without --url, a non-interactive
        // --write-cacert or broken policy markers refused: an error, with a file left behind.
        Path properties = dir.resolve("midgie.properties");
        Path policy = dir.resolve("midgie.policy");
        Files.writeString(policy, "# --- begin midgie suggestions — regenerated by 'init --write-policy'; "
                + "edits here are lost ---\n", StandardCharsets.UTF_8);

        Result noServer = run("init", "--write-properties", properties.toString(), "--create-state");
        Result noConsole = run("init", "--write-properties", properties.toString(), "--write-cacert",
                dir.resolve("ca.pem").toString(), "--url", url);
        Result brokenMarkers = run("init", dir.toString(), "--write-properties", properties.toString(),
                "--write-policy", policy.toString(), "--url", url, "-u", "administrator", "--password", "s3cret");

        for (Result result : List.of(noServer, noConsole, brokenMarkers)) {
            assertEquals(2, result.exit, result.err);
        }
        assertTrue(noConsole.err.contains("non-interactive"), noConsole.err);
        assertTrue(brokenMarkers.err.contains("no matching end marker"), brokenMarkers.err);
        assertFalse(Files.exists(properties), "nothing written for a run that failed");
        assertTrue(requests.isEmpty(), requests.toString());
    }

    @Test
    void aCaChainWrittenToStdoutIsAllThatIsOnStdout() throws Exception {
        // The certificate listing went to stdout as well, into the PEM being piped.
        Assumptions.assumeTrue(RigTls.available(), "no rig certificates at docker/tls");
        com.sun.net.httpserver.HttpsServer tls = RigTls.server();
        tls.start();
        try {
            Result result = run("init", "--write-cacert", "-", "--yes",
                    "--url", "https://127.0.0.1:" + tls.getAddress().getPort() + "/midpoint");

            assertEquals(0, result.exit, result.err);
            assertTrue(result.out.contains("-----BEGIN CERTIFICATE-----"), result.out);
            assertFalse(result.out.contains("presented"), "the listing belongs on stderr: " + result.out);
            assertTrue(result.err.contains("presented"), result.err);
        } finally {
            tls.stop(0);
        }
    }

    @Test
    void twoFilesCannotBothGoToStdout() {
        Result result = run("init", "--write-properties", "-", "--write-cacert", "-", "--url", url, "--yes");

        assertEquals(2, result.exit, result.out);
        assertEquals("", result.out);
    }

    @Test
    void theIdentityReportedIsTheOneDeployUsesUnderApp(@TempDir Path dir) throws Exception {
        // init had no --app, so with the deploy tracking the tree under a fixed name it still reported the
        // derived identity.
        Files.writeString(dir.resolve("role.xml"), "<role/>", StandardCharsets.UTF_8);
        Assumptions.assumeTrue(initRepository(dir), "git is not usable here");

        Result result = run("init", dir.toString(), "--app", "billing", "--create-state",
                "--url", url, "-u", "administrator", "--password", "s3cret");

        assertEquals(0, result.exit, result.err);
        assertTrue(result.out.contains("tracked as 'billing'"), result.out);
    }

    @Test
    void aRefusedStepChangesNothingOnTheServerFirst(@TempDir Path dir) throws Exception {
        // One run can do several steps, and the refusals all happen before any of them. Without that, a
        // mistyped path exited 2 having already created the state object, so the operator saw an error for
        // a command that had in fact changed the server.
        Path existing = dir.resolve("midgie.properties");
        Files.writeString(existing, "# mine\n", StandardCharsets.UTF_8);

        Result result = run("init", "--create-state", "--write-properties", existing.toString(),
                "--url", url, "-u", "administrator", "--password", "s3cret");

        assertEquals(2, result.exit, result.err);
        assertEquals("# mine\n", Files.readString(existing, StandardCharsets.UTF_8), "left untouched");
        assertTrue(requests.isEmpty(),
                "a rejected invocation must not have changed the server first: " + requests);
    }

    @Test
    void theBuiltInRulesAreWrittenAsActiveLinesThatChangeNothing(@TempDir Path dir) throws Exception {
        // The seeded file shows the whole policy in effect: midgie's built-in rules as lines a deploy applies,
        // whether or not the tree holds that type — they apply to every tree, file or not.
        Path tree = Files.createDirectories(dir.resolve("config"));
        Files.writeString(tree.resolve("task.xml"), task("Recompute", "<executionState>suspended</executionState>"),
                StandardCharsets.UTF_8);
        Path policy = dir.resolve("midgie.policy");

        Result result = run("init", tree.toString(), "--url", url, "-u", "administrator", "--password", "s3cret",
                "--write-policy", policy.toString());

        assertEquals(0, result.exit, result.err);
        assertTrue(result.out.contains("and the 35 built-in rule(s)"), result.out);
        String content = Files.readString(policy, StandardCharsets.UTF_8);
        assertTrue(content.contains("\nTaskType/*/executionState  apply=on-create\n"), content);
        assertTrue(content.contains("\nUserType/*/credentials  apply=on-create\n"),
                "a built-in rule for a type the tree does not hold is listed too:\n" + content);
        assertTrue(content.indexOf("--- built-in rules") < content.indexOf("# --- end midgie suggestions"),
                "the copy lives inside the regenerated block, so a re-run keeps it current:\n" + content);
        assertTrue(content.contains("\n#UserType/*/description  apply=if-absent\n"),
                "the gentler alternative is still shown as an example:\n" + content);
        assertFalse(content.contains("#TaskType/*/executionState  apply=on-create"),
                "and no example repeats what the built-in section shows:\n" + content);

        // The file carries the rules itself...
        assertEquals(ApplyRules.Mode.ON_CREATE, Policy.load(policy.toFile())
                .resolveFor("TaskType", "Recompute", null, baseline()).apply.modeOf("executionState"), content);
        // ...and as deploy reads it, beside the built-ins, it resolves exactly as no file at all does.
        Policy withFile = Policy.effective(policy.toFile());
        Policy withoutFile = Policy.effective(null);
        for (String[] item : new String[][] {{"TaskType", "executionState"}, {"TaskType", "schedulingState"},
                {"UserType", "credentials/password/value"}, {"UserType", "activation/administrativeStatus"},
                {"UserType", "activation/lockoutStatus"}, {"UserType", "activation/lockoutExpirationTimestamp"},
                {"ResourceType", "administrativeOperationalState"}, {"ResourceType", "schema/definition"},
                {"ResourceType", "schema/generationConstraints"}, {"ResourceType", "cacheInvalidationTimestamp"},
                {"UserType", "description"}}) {
            assertEquals(withoutFile.resolveFor(item[0], "x", null, baseline()).apply.modeOf(item[1]),
                    withFile.resolveFor(item[0], "x", null, baseline()).apply.modeOf(item[1]),
                    item[0] + "/" + item[1] + ":\n" + content);
        }
        // Restating a built-in is documentation, not a typo: no "matched no object" for a tree without users.
        assertEquals(List.of(), withFile.unmatchedRules(), content);
    }

    @Test
    void aTreeOfOtherTypesStillGetsTheBuiltInSection(@TempDir Path dir) throws Exception {
        Path tree = Files.createDirectories(dir.resolve("config"));
        Files.writeString(tree.resolve("org.xml"), org("people"), StandardCharsets.UTF_8);
        Path policy = dir.resolve("midgie.policy");

        Result result = run("init", tree.toString(), "--url", url, "-u", "administrator", "--password", "s3cret",
                "--write-policy", policy.toString());

        assertEquals(0, result.exit, result.err);
        String content = Files.readString(policy, StandardCharsets.UTF_8);
        assertTrue(content.contains("--- built-in rules"), content);
        assertTrue(content.contains("\nTaskType/*/executionState  apply=on-create\n"), content);
        assertTrue(result.out.contains("the defaults cover this tree"), result.out);
    }

    private static StrategyOptions.Resolved baseline() {
        return new StrategyOptions.Resolved(DiffEngine.Scope.PRESENT,
                DiffEngine.EquivalencePlan.auto(), // the CLI default the seeded policy is layered over
                DiffEngine.MultiValueStrategy.replaceAll(), false);
    }

    /** A resource whose schemaHandling/objectType carries the whole kind+intent natural key. */
    private static String resource(String name) {
        return "<resource xmlns=\"" + NS + "\" oid=\"" + resourceOid(name) + "\">\n"
                + "  <name>" + escapeXml(name) + "</name>\n"
                + "  <schemaHandling><objectType>\n"
                + "    <kind>account</kind><intent>default</intent>\n"
                + "  </objectType></schemaHandling>\n"
                + "</resource>";
    }

    /** The same resource as the server holds it: with an object type the tree does not declare. */
    private static String liveResource(String name) {
        return resource(name).replace("</schemaHandling>",
                "<objectType><kind>entitlement</kind><intent>group</intent></objectType></schemaHandling>");
    }

    /** One OID per name, so two resources in a tree are two objects rather than one contradicting itself. */
    private static String resourceOid(String name) {
        return java.util.UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static String escapeXml(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;");
    }

    private void serve(String restType, String... objects) {
        live.put(restType, List.of(objects));
    }

    private static boolean gitInit(Path dir) throws Exception {
        for (String[] command : new String[][] {{"git", "init", "-q", "."},
                {"git", "config", "user.email", "test@example.invalid"}, {"git", "config", "user.name", "midgie test"},
                {"git", "add", "-A"}, {"git", "commit", "-qm", "initial"}}) {
            try {
                Process process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
                process.getInputStream().readAllBytes();
                if (process.waitFor() != 0) {
                    return false;
                }
            } catch (IOException e) {
                return false;
            }
        }
        return true;
    }

    private static String task(String name, String body) {
        return "<task xmlns=\"" + NS + "\" oid=\"33333333-3333-3333-3333-333333333333\">\n"
                + "  <name>" + name + "</name>\n  " + body + "\n</task>";
    }

    private static String org(String name) {
        return "<org xmlns=\"" + NS + "\" oid=\"22222222-2222-2222-2222-222222222222\">\n"
                + "  <name>" + name + "</name>\n</org>";
    }

    // --- stub server ---

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        requests.add(method + " " + path);
        String objectsType = path.endsWith("/search")
                ? path.substring(path.lastIndexOf('/', path.length() - "/search".length() - 1) + 1,
                        path.length() - "/search".length())
                : null;

        if (objectsType != null && live.containsKey(objectsType)) {
            StringBuilder list = new StringBuilder(
                    "<objectList xmlns=\"http://midpoint.evolveum.com/xml/ns/public/common/api-types-3\""
                            + " xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">");
            for (String object : live.get(objectsType)) {
                String oid = object.replaceAll("(?s).*? oid=\"([^\"]+)\".*", "$1");
                String name = object.replaceAll("(?s).*?<name>([^<]*)</name>.*", "$1");
                if (body.contains(oid) || body.contains(name)) {
                    list.append(object.replaceFirst("^<(\\w+) ", "<object xsi:type=\"c:"
                            + objectTypeName(objectsType) + "\" xmlns:c=\"" + NS + "\" "));
                    list.setLength(list.length() - ("</" + object.replaceAll("(?s)^<(\\w+).*", "$1") + ">").length());
                    list.append("</object>");
                }
            }
            respond(exchange, 200, list.append("</objectList>").toString());
        } else if (path.endsWith("/lookupTables/search")) {
            respond(exchange, 200, stateExists
                    ? "<objectList xmlns=\"http://midpoint.evolveum.com/xml/ns/public/common/api-types-3\">"
                            + "<object xmlns=\"" + NS + "\" xsi:type=\"LookupTableType\""
                            + " xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\""
                            + " oid=\"33333333-3333-3333-3333-333333333333\">"
                            + "<name>" + SyncState.TABLE_NAME + "</name></object></objectList>"
                    : "<objectList xmlns=\"http://midpoint.evolveum.com/xml/ns/public/common/api-types-3\"/>");
        } else if (path.contains("/lookupTables/33333333")) {
            respond(exchange, 200, "<lookupTable xmlns=\"" + NS + "\""
                    + " oid=\"33333333-3333-3333-3333-333333333333\"><name>" + SyncState.TABLE_NAME
                    + "</name><lifecycleState>active</lifecycleState></lookupTable>");
        } else if ("POST".equals(method) && path.endsWith("/lookupTables")) {
            exchange.getResponseHeaders().add("Location",
                    "http://127.0.0.1/midpoint/ws/rest/lookupTables/33333333-3333-3333-3333-333333333333");
            respond(exchange, 201, "");
        } else if (path.endsWith("/nodes") || path.endsWith("/schemas")) {
            respond(exchange, 200, "<objectList xmlns=\"http://midpoint.evolveum.com/xml/ns/public/"
                    + "common/api-types-3\"/>");
        } else {
            respond(exchange, 404, "not found");
        }
    }

    private static String objectTypeName(String restType) {
        switch (restType) {
            case "resources":
                return "ResourceType";
            case "orgs":
                return "OrgType";
            default:
                return "TaskType";
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        if (status == 204 || bytes.length == 0) {
            exchange.sendResponseHeaders(status, -1);
        } else {
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    // --- CLI harness ---

    private static boolean initRepository(Path dir) throws Exception {
        for (String[] command : new String[][] {{"git", "init", "-q", "."},
                {"git", "config", "user.email", "test@example.invalid"}, {"git", "config", "user.name", "midgie test"},
                {"git", "add", "-A"}, {"git", "commit", "-qm", "initial"}}) {
            Process process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            if (!process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS) || process.exitValue() != 0) {
                return false;
            }
        }
        return true;
    }

    // --- --write-idea ---

    @Test
    void writeIdeaWritesAPomAndAStudioEnvironmentPerProfileOfTheTree(@TempDir Path dir) throws Exception {
        Path project = Files.createDirectories(dir.resolve("project"));
        Path tree = Files.createDirectories(project.resolve("objects"));
        Files.writeString(tree.resolve(".midgie.properties"), "profiles = dev, prod\n", StandardCharsets.UTF_8);
        // The user's file says where the profiles go, and declares one of another tree, which stays out.
        Result result = withUserConfig(dir, """
                profiles = other
                dev.url = http://dev.example/midpoint/ws/rest
                dev.insecure = true
                other.url = http://other.example/midpoint
                """, tree, () -> run("init", "--write-idea", project.toString()));

        assertEquals(0, result.exit, result.err);
        assertTrue(requests.isEmpty(), "no server was needed: " + requests);

        String pom = Files.readString(project.resolve("pom.xml"), StandardCharsets.UTF_8);
        assertTrue(pom.contains("<midpoint.version>" + VersionSupport.compileTimeVersion() + "</midpoint.version>"),
                pom);
        assertTrue(pom.contains("<artifactId>model-impl</artifactId>"), pom);
        Io.parseXmlFile(project.resolve("pom.xml").toFile());   // well-formed, or Maven refuses it too
        assertEquals("rw-r--r--", java.nio.file.attribute.PosixFilePermissions.toString(
                Files.getPosixFilePermissions(project.resolve("pom.xml"))), "project content, not a secret");

        String studio = Files.readString(project.resolve(".idea/midpoint.xml"), StandardCharsets.UTF_8);
        assertTrue(studio.contains("<component name=\"EnvironmentManager\">"), studio);
        assertTrue(studio.contains("<option name=\"name\" value=\"dev\"/>"), studio);
        assertTrue(studio.contains("<option name=\"url\" value=\"http://dev.example/midpoint\"/>"),
                "Studio wants midPoint's address, without the REST suffix midgie also takes: " + studio);
        assertTrue(studio.contains("<option name=\"ignoreSslErrors\" value=\"true\"/>"), studio);
        assertFalse(studio.contains("other.example"), "a profile only the user's file declares: " + studio);
        assertTrue(result.out.contains("No Studio environment for prod"), result.out);

        String gitignore = Files.readString(project.resolve(".idea/.gitignore"), StandardCharsets.UTF_8);
        assertTrue(gitignore.contains("/midpoint.xml"), gitignore);
        assertTrue(gitignore.contains("/workspace.xml"), "IntelliJ's own entries, which it no longer adds: "
                + gitignore);

        // What midgie writes for the editor, midgie must pass over in the tree.
        Files.copy(project.resolve("pom.xml"), tree.resolve("pom.xml"));
        Result deploy = run("deploy", tree.toString());
        assertFalse(deploy.err.contains("pom.xml"), deploy.err);
    }

    @Test
    void reRunningWriteIdeaChangesOnlyTheVersionAndTheProfilesEnvironments(@TempDir Path dir) throws Exception {
        Path project = Files.createDirectories(dir.resolve("project"));
        Files.writeString(project.resolve(".midgie.properties"), "profiles = dev\n", StandardCharsets.UTF_8);
        String ownPom = IdeaProject.pomFor("mine", "4.10.0").replace("</dependencies>",
                "    <dependency><groupId>x</groupId><artifactId>my-connector</artifactId></dependency>\n"
                        + "    </dependencies>");
        Files.writeString(project.resolve("pom.xml"), ownPom, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(project.resolve("pom.xml"),
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw-r--"));
        Files.createDirectories(project.resolve(".idea"));
        Files.writeString(project.resolve(".idea/midpoint.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project version="4">
                  <component name="EnvironmentManager">
                    <option name="environments">
                      <list>
                        <Environment>
                          <option name="id" value="keep-this-id" />
                          <option name="name" value="dev" />
                          <option name="url" value="http://old.example/midpoint" />
                        </Environment>
                        <Environment>
                          <option name="id" value="local-id" />
                          <option name="name" value="Local" />
                          <option name="url" value="http://localhost:8080/midpoint" />
                        </Environment>
                      </list>
                    </option>
                    <option name="selectedId" value="local-id" />
                  </component>
                </project>
                """, StandardCharsets.UTF_8);

        Result result = withUserConfig(dir, "dev.url = http://dev.example/midpoint\n", project,
                () -> run("init", "--write-idea", project.toString()));

        assertEquals(0, result.exit, result.err);
        String pom = Files.readString(project.resolve("pom.xml"), StandardCharsets.UTF_8);
        assertTrue(pom.contains("<midpoint.version>" + VersionSupport.compileTimeVersion() + "</midpoint.version>"),
                pom);
        assertTrue(pom.contains("my-connector"), "the rest of the pom is the user's: " + pom);
        assertEquals("rw-rw-r--", java.nio.file.attribute.PosixFilePermissions.toString(
                Files.getPosixFilePermissions(project.resolve("pom.xml"))), "and so are its permissions");

        String studio = Files.readString(project.resolve(".idea/midpoint.xml"), StandardCharsets.UTF_8);
        assertTrue(studio.contains("value=\"keep-this-id\""), "the environment keeps its id: " + studio);
        assertTrue(studio.contains("http://dev.example/midpoint"), studio);
        assertFalse(studio.contains("old.example"), studio);
        assertTrue(studio.contains("http://localhost:8080/midpoint"), "an environment of the user's own: " + studio);
        assertTrue(studio.contains("<option name=\"selectedId\" value=\"local-id\"/>"), "the selection: " + studio);
        assertEquals(1, countOf(studio, "<option name=\"name\" value=\"dev\"/>"), studio);

        // Run once more: nothing left to change.
        Result again = withUserConfig(dir, "dev.url = http://dev.example/midpoint\n", project,
                () -> run("init", "--write-idea", project.toString()));
        assertEquals(0, again.exit, again.err);
        assertTrue(again.out.contains("already names midPoint"), again.out);
        assertTrue(again.out.contains("The Studio environment dev in ") && again.out.contains(
                " already matches the profile defined in " + project.resolve(".midgie.properties")), again.out);
        assertEquals(1, countOf(Files.readString(project.resolve(".gitignore"), StandardCharsets.UTF_8),
                "/credentials.kdbx"), "Studio's credentials are ignored once");
        assertFalse(Files.exists(project.resolve("objects")), "not asked, so the tree stays: " + again.out);
        assertTrue(again.out.contains("Not asked, so the tree stays"), again.out);
    }

    @Test
    void aTreeAtTheProjectsRootMovesIntoObjectsWithWhatItsConfigNames(@TempDir Path dir) throws Exception {
        Path project = Files.createDirectories(dir.resolve("project"));
        Files.writeString(project.resolve(".midgie.properties"), "profiles = dev\npolicy = midgie.policy\n",
                StandardCharsets.UTF_8);
        Files.writeString(project.resolve("midgie.policy"), "", StandardCharsets.UTF_8);
        Files.createDirectories(project.resolve("roles"));
        Files.writeString(project.resolve("roles/a.xml"), "<role xmlns=\"" + NS + "\"><name>a</name></role>",
                StandardCharsets.UTF_8);
        Files.writeString(project.resolve("top.xml"), "<role xmlns=\"" + NS + "\"><name>top</name></role>",
                StandardCharsets.UTF_8);
        Files.writeString(project.resolve("README.md"), "# mine", StandardCharsets.UTF_8);
        Files.createDirectories(project.resolve("docs"));
        Files.writeString(project.resolve("docs/notes.md"), "notes", StandardCharsets.UTF_8);

        Result result = withUserConfig(dir, "dev.url = http://dev.example/midpoint\n", project,
                () -> run("init", "--write-idea", project.toString(), "--yes"));

        assertEquals(0, result.exit, result.err);
        Path tree = project.resolve("objects");
        for (String moved : new String[] {".midgie.properties", "midgie.policy", "roles/a.xml", "top.xml"}) {
            assertTrue(Files.exists(tree.resolve(moved)), moved + " moves with the tree: " + result.out);
            assertFalse(Files.exists(project.resolve(moved)), moved + " is gone from the root");
        }
        assertTrue(Files.exists(project.resolve("README.md")), "the project's own files stay");
        assertTrue(Files.exists(project.resolve("docs/notes.md")), "a folder without midPoint XML stays");
        assertTrue(Files.exists(project.resolve("pom.xml")), "the pom goes into the project, not the tree");
        assertTrue(Files.readString(project.resolve(".idea/midpoint.xml"), StandardCharsets.UTF_8)
                .contains("http://dev.example/midpoint"), "the profiles were read before the move");
        assertTrue(Files.readString(project.resolve(".gitignore"), StandardCharsets.UTF_8)
                .contains("/credentials.kdbx"));
        assertTrue(result.out.contains("Commit the move"), result.out);
    }

    @Test
    void aPathOutsideTheProjectKeepsTheTreeWhereItIs(@TempDir Path dir) throws Exception {
        Path project = Files.createDirectories(dir.resolve("project"));
        Files.writeString(project.resolve(".midgie.properties"), "rollback-plan = ../nets\n",
                StandardCharsets.UTF_8);
        Files.writeString(project.resolve("top.xml"), "<role xmlns=\"" + NS + "\"><name>top</name></role>",
                StandardCharsets.UTF_8);

        Result result = withUserConfig(dir, "", project,
                () -> run("init", "--write-idea", project.toString(), "--yes"));

        assertEquals(0, result.exit, result.err);
        assertFalse(Files.exists(project.resolve("objects")), result.out);
        assertTrue(Files.exists(project.resolve("top.xml")), result.out);
        assertTrue(result.out.contains("rollback-plan = ../nets") && result.out.contains("points outside"),
                result.out);
    }

    @Test
    void aProjectWithoutATreeGetsObjectsWhenAsked(@TempDir Path dir) throws Exception {
        Path project = Files.createDirectories(dir.resolve("project"));

        Result unasked = withUserConfig(dir, "", project, () -> run("init", "--write-idea", project.toString()));
        assertEquals(0, unasked.exit, unasked.err);
        assertFalse(Files.exists(project.resolve("objects")), "not without being asked: " + unasked.out);
        assertTrue(unasked.out.contains("Not asked, so no tree was created"), unasked.out);

        Result result = withUserConfig(dir, "", project,
                () -> run("init", "--write-idea", project.toString(), "--yes"));
        assertEquals(0, result.exit, result.err);
        String template = Files.readString(project.resolve("objects/.midgie.properties"), StandardCharsets.UTF_8);
        assertTrue(template.contains("NOT settable here"), "the tree-local template: " + template);
        assertTrue(result.out.contains("Declare the profiles there"), result.out);
    }

    @Test
    void writeIdeaWantsAFolder(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("a.txt"), "x", StandardCharsets.UTF_8);

        Result result = run("init", "--write-idea", file.toString());

        assertEquals(2, result.exit);
        assertTrue(result.err.contains("is not one"), result.err);
        assertFalse(Files.exists(dir.resolve("pom.xml")));
    }

    /**
     * Run from inside {@code tree}, with {@code content} as the user's own config file and nothing else of the
     * machine's: the home folder is under {@code dir}, so whatever the developer keeps in theirs stays out of
     * the test. Both are read from the system properties, so setting those is enough; every path the tests
     * pass is absolute.
     */
    private static Result withUserConfig(Path dir, String content, Path tree,
            java.util.function.Supplier<Result> body) throws IOException {
        Path home = Files.createDirectories(dir.resolve("home"));
        Files.writeString(home.resolve(".midgie.properties"), content, StandardCharsets.UTF_8);
        String originalHome = System.getProperty("user.home");
        String originalDir = System.getProperty("user.dir");
        System.setProperty("user.home", home.toString());
        System.setProperty("user.dir", tree.toString());
        try {
            return body.get();
        } finally {
            System.setProperty("user.home", originalHome);
            System.setProperty("user.dir", originalDir);
        }
    }

    private static Result run(String... args) {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            int exit = Main.commandLine().execute(args);
            return new Result(exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
    }

    private record Result(int exit, String out, String err) {
    }
}
