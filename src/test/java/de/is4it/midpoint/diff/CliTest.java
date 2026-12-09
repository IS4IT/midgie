/*
 * Copyright (c) 2026 IS4IT
 *
 * SPDX-License-Identifier: EUPL-1.2
 */
package de.is4it.midpoint.diff;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import picocli.CommandLine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Command-layer tests driving the real CLI offline (no server), covering the argument validation and
 * exit-code contract that the engine and rig-gated tests don't. Uses the committed {@code examples/}
 * role pair (differ only in {@code description}).
 */
class CliTest {

    private static final String A = "examples/a.xml"; // desired: "Desired description"
    private static final String B = "examples/b.xml"; // current: "Current description"
    private static final String DEAD_HOST = "http://localhost:1/midpoint";

    // --- usage / validation errors -> exit 2 (these fail fast, before any prism context or network) ---

    @Test
    void optionsThatOnlyMeanSomethingLiveAreNamedOnAnOfflineDiff() {
        Result r = run("diff", "examples/a.xml", "examples/b.xml", "--no-prune", "-u", "admin");

        assertTrue(r.err.contains("--no-prune, --user have no effect on an offline diff"), r.err);
    }

    @Test
    void missingCurrentFileIsAUsageError() {
        Result r = run("diff", A);
        assertEquals(2, r.exit);
        assertTrue(r.err.contains("CURRENT"), r.err);
    }

    @Test
    void liveFileAndHostAreMutuallyExclusive() {
        Result r = run("diff", A, B, "--url", DEAD_HOST);
        assertEquals(2, r.exit);
        assertTrue(r.err.contains("not both"), r.err);
    }

    @Test
    void badScopeExitsTwo() {
        assertEquals(2, run("diff", A, B, "--scope", "nope").exit);
    }

    @Test
    void badEquivalenceExitsTwo() {
        Result r = run("diff", A, B, "--equivalence", "nope");
        assertEquals(2, r.exit);
        assertTrue(r.err.contains("auto|real-value"), "the message must list auto as a value: " + r.err);
    }

    @Test
    void equivalenceAutoIsAcceptedAndIsTheDefault() {
        // a.xml vs b.xml differ in <description> only, so both runs are the same one-line drift; what is
        // being pinned is that 'auto' parses and that omitting --equivalence means exactly it.
        Result explicit = run("diff", A, B, "--equivalence", "auto");
        assertEquals(1, explicit.exit, explicit.err);
        assertEquals(explicit.out, run("diff", A, B).out, "the default must be --equivalence auto");
        assertFalse(explicit.err.contains("prism-experimental"),
                "auto must not carry natural-keys' experimental note: " + explicit.err);
    }

    @Test
    void theOptOutFlagsAreOfferedAndTheOldPositiveOnesStillParse() {
        // Creating and name-matching default on, so help offers the --no-… forms; the positive spellings
        // are kept parsing (hidden, inert) because scripts and docs written before the flip pass them.
        Result help = run("diff", "--help");
        assertEquals(0, help.exit);
        assertTrue(help.out.contains("--no-match-by-name"), "the opt-out must be documented: " + help.out);

        for (String spelling : new String[] {"--match-by-name", "-m"}) {
            Result r = run("diff", A, B, spelling);
            assertEquals(1, r.exit, spelling + " must still parse (a.xml vs b.xml differ): " + r.err);
            assertFalse(r.err.contains("Unknown option"), r.err);
        }
    }

    @Test
    void badMultivalueExitsTwo() {
        assertEquals(2, run("diff", A, B, "--multivalue", "nope").exit);
    }

    @Test
    void malformedPathOverrideExitsTwo() {
        assertEquals(2, run("diff", A, B, "--path", "assignment").exit); // missing "=merge|replace"
    }

    @Test
    void deployDryRunWithoutHostExitsTwo() {
        Result r = run("deploy", A, "--dry-run");
        assertEquals(2, r.exit);
        assertTrue(r.err.contains("--url"), r.err);
    }

    @Test
    void liveDiffHostWithoutPasswordExitsTwo() {
        Result r = run("diff", A, "--url", DEAD_HOST, "--user", "u");
        assertEquals(2, r.exit);
        assertTrue(r.err.contains("--password"), r.err);
    }

    @Test
    void aHardErrorExitsTwoNotOne() {
        // 1 means "differences found" in this tool's contract, so picocli's default of 1 for an execution
        // exception reported phantom drift to a CI gate for a typo'd flag — with a Java stack trace attached.
        Result r = run("diff", A, "--url", DEAD_HOST, "--user", "u", "--password", "p",
                "--cacert", "/no/such/ca.pem");

        assertEquals(2, r.exit, "a setup failure is an error, not drift: " + r.err);
        assertFalse(r.err.contains("\tat "), "and no stack trace is dumped at the operator: " + r.err);
    }

    @Test
    void noSubcommandIsAUsageErrorOnStderr() {
        // Help on stdout with exit 0 means 'midgie $ARGS > delta.xml' with an empty $ARGS writes the help
        // text into the payload file and calls it a success.
        Result r = run();

        assertEquals(2, r.exit, r.err);
        assertTrue(r.err.contains("Usage:"), "usage belongs on stderr: " + r.err);
        assertTrue(r.out.isBlank(), "and must not pollute the payload stream: " + r.out);
    }

    @Test
    void aMistypedPasswordFlagDoesNotEchoTheSecret() {
        // picocli's default parameter-exception handler echoes unmatched tokens verbatim, so a single typo
        // published the password into whatever log the run went to.
        Result r = run("diff", A, B, "--pasword", "hunter2");

        assertEquals(2, r.exit);
        assertFalse(r.err.contains("hunter2"), "the value must not be echoed: " + r.err);
        assertTrue(r.err.contains("--pasword"), "but the offending option is still named: " + r.err);
    }

    @Test
    void aLiveDiffOfStdinLeavesNoCopyBehind() throws Exception {
        // The copy is the desired object verbatim, and it used to stay in the shared temp directory until the JVM
        // exited — for good, if the run was killed.
        java.nio.file.Path tmp = java.nio.file.Path.of(System.getProperty("java.io.tmpdir"));
        java.util.function.Supplier<java.util.Set<String>> copies = () -> {
            try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.list(tmp)) {
                return files.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("midgie-stdin-"))
                        .collect(java.util.stream.Collectors.toSet());
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };
        java.util.Set<String> before = copies.get();
        java.io.InputStream originalIn = System.in;
        try {
            System.setIn(new java.io.FileInputStream(A));
            run("diff", "-", "--url", DEAD_HOST, "-u", "u", "--password", "p");
        } finally {
            System.setIn(originalIn);
        }
        java.util.Set<String> left = copies.get();
        left.removeAll(before);
        assertTrue(left.isEmpty(), "the copy of stdin must be gone once the diff is: " + left);
    }

    @Test
    void aSecretJoinedToAMistypedOptionIsWithheldToo() {
        Result r = run("diff", A, B, "--pasword=hunter2", "-Phunter2");

        assertEquals(2, r.exit);
        assertFalse(r.err.contains("hunter2"), "the value must not be echoed: " + r.err);
        assertTrue(r.err.contains("--pasword=***") && r.err.contains("-P***"), r.err);
    }

    @Test
    void anErrorThatEscapesTheCommandExitsTwoNotOne() {
        // An uncaught Error ended the JVM with 1, which is "differences found" to a CI gate.
        @picocli.CommandLine.Command(name = "boom")
        class Boom implements Runnable {
            @Override
            public void run() {
                throw new StackOverflowError("deeply nested");
            }
        }
        PrintStream originalErr = System.err;
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        try {
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            assertEquals(2, Main.run(() -> new picocli.CommandLine(new Boom()), new String[0]));
        } finally {
            System.setErr(originalErr);
        }
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("StackOverflowError"), err.toString());
    }

    @Test
    void aPayloadThatCannotBeWrittenFailsInsteadOfPassingForWritten() {
        // A closed pipe or a full disk only sets PrintStream's error flag; unchecked, an empty body went out
        // with the exit code of a complete one.
        PrintStream originalOut = System.out;
        try {
            System.setOut(new PrintStream(new java.io.OutputStream() {
                @Override
                public void write(int b) throws java.io.IOException {
                    throw new java.io.IOException("No space left on device");
                }
            }, true, StandardCharsets.UTF_8));
            java.io.IOException e = org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
                    () -> Io.writePayload(null, "<objectModification/>"));
            assertTrue(e.getMessage().contains("standard output"), e.getMessage());
        } finally {
            System.setOut(originalOut);
        }
    }

    // --- local inputs are checked before the server is contacted ---

    @Test
    void aMissingDesiredFileIsReportedInsteadOfAConnectionError() {
        // The dead host is the point: reading the input used to wait on the schema round trip, so a typo'd
        // path came back as whatever the network said. What failed here is knowable without a socket.
        Result r = run("diff", "/no/such/desired.xml", "--url", DEAD_HOST, "-u", "u", "--password", "p");

        assertEquals(2, r.exit);
        assertTrue(r.err.contains("/no/such/desired.xml"), r.err);
        assertTrue(r.err.contains("no such file or directory"), r.err);
    }

    @Test
    void aMalformedDesiredFileIsReportedInsteadOfAConnectionError(@TempDir Path dir) throws IOException {
        Path broken = dir.resolve("broken.xml");
        Files.writeString(broken, "<role><name>Unclosed</name>", StandardCharsets.UTF_8);

        Result r = run("diff", broken.toString(), "--url", DEAD_HOST, "-u", "u", "--password", "p");

        assertEquals(2, r.exit);
        assertTrue(r.err.contains("not well-formed XML"), r.err);
    }

    @Test
    void aFolderGivenToALiveDiffNamesTheDryRunInstead(@TempDir Path dir) {
        Result r = run("diff", dir.toString(), "--url", DEAD_HOST, "-u", "u", "--password", "p");

        assertEquals(2, r.exit);
        assertTrue(r.err.contains(dir + " is a folder"), r.err);
        assertTrue(r.err.contains("midgie deploy " + dir + " --dry-run"), r.err);
        assertFalse(r.err.contains("well-formed"), r.err);
    }

    @Test
    void aFolderGivenToAnOfflineDiffIsRefused(@TempDir Path dir) {
        Result r = run("diff", A, dir.toString());

        assertEquals(2, r.exit);
        assertTrue(r.err.contains(dir + " is a folder; an offline diff compares two files"), r.err);
    }

    @Test
    void liveDiffChecksItsInputBeforeTheServerToo() {
        Result r = run("diff", "/no/such/desired.xml", "--url", DEAD_HOST, "-u", "u", "--password", "p");

        assertEquals(2, r.exit);
        assertTrue(r.err.contains("no such file or directory"), r.err);
    }

    // --- happy paths ---

    @Test
    void diffOfTwoFilesReportsDriftWithExitOne() {
        Result r = run("diff", A, B, "--format", "summary");
        assertEquals(1, r.exit, r.err);
        assertTrue(r.out.contains("replace description"), r.out);
    }

    @Test
    void diffOfIdenticalFilesReportsNoDriftWithExitZero() {
        Result r = run("diff", A, A, "--format", "summary");
        assertEquals(0, r.exit, r.err);
        assertTrue(r.out.contains("No differences"), r.out);
    }

    @Test
    void unknownFormatExitsTwo() {
        Result r = run("diff", A, B, "--format", "bogus");
        assertEquals(2, r.exit);
        assertTrue(r.err.contains("--format"), r.err);
    }

    // --- accrued-in-place merge guard (D5) ---

    @Test
    void mergeUnderNaturalKeysRefusesAccruedInPlaceEdit(@TempDir Path dir) throws Exception {
        String[] files = accruedMergeScenario(dir);
        Result r = run("diff", files[0], files[1], "--path", "assignment=merge", "--equivalence", "natural-keys");
        assertEquals(2, r.exit, r.err);
        assertTrue(r.err.contains("refusing to merge"), r.err);
    }

    @Test
    void allowInplaceMergeProceedsWithWarning(@TempDir Path dir) throws Exception {
        String[] files = accruedMergeScenario(dir);
        Result r = run("diff", files[0], files[1], "--path", "assignment=merge",
                "--equivalence", "natural-keys", "--allow-inplace-merge", "--format", "summary");
        assertEquals(1, r.exit, r.err);
        assertTrue(r.err.contains("accrued"), r.err);
    }

    @Test
    void realValueMergeIsNotRefused(@TempDir Path dir) throws Exception {
        // Same inputs under the default real-value strategy: a clean union (add the new value, keep the
        // accrued one), so nothing is edited in place and the run is not refused.
        String[] files = accruedMergeScenario(dir);
        Result r = run("diff", files[0], files[1], "--path", "assignment=merge", "--format", "summary");
        assertEquals(1, r.exit, r.err);
    }

    /** {desired, live} paths: live has an accrued assignment[2]; desired swaps in a new managed assignment[3]. */
    private static String[] accruedMergeScenario(Path dir) throws IOException {
        Path desired = dir.resolve("desired.xml");
        Path live = dir.resolve("live.xml");
        Files.writeString(desired, user(assignment("1", "role-1"), assignment("3", "role-3")), StandardCharsets.UTF_8);
        Files.writeString(live, user(assignment("1", "role-1"), assignment("2", "role-2")), StandardCharsets.UTF_8);
        return new String[] {desired.toString(), live.toString()};
    }

    private static String user(String... assignments) {
        return "<user xmlns=\"http://midpoint.evolveum.com/xml/ns/public/common/common-3\""
                + " xmlns:c=\"http://midpoint.evolveum.com/xml/ns/public/common/common-3\""
                + " oid=\"22222222-2222-2222-2222-222222222222\">\n"
                + "  <name>jack</name>\n" + String.join("", assignments) + "</user>";
    }

    private static String assignment(String id, String targetOid) {
        return "  <assignment id=\"" + id + "\"><targetRef oid=\"" + targetOid + "\" type=\"c:RoleType\"/></assignment>\n";
    }

    // --- CLI harness ---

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
