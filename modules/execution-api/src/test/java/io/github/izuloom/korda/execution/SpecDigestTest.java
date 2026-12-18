package io.github.izuloom.korda.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.execution.internal.ExecutionCodec;
import io.github.izuloom.korda.execution.journal.TestFixtures;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.BlobRef;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;

/**
 * Deterministic canonical framing and digest verification covering both 570-byte XA-A oracle
 * vectors, map-order permutation invariance, independent field sensitivity, and strict codec
 * decoding (XA-A, XA-P).
 */
class SpecDigestTest {
    private static final String ORACLE_AS_SPECIFIED =
            "1a5bae8e934e47f19683a0900553cf0d6e2496d6464a9a4c88d9bc4d13e57e38";
    private static final String ORACLE_REVERSED_ARGV =
            "0e06a7c3699f17108a9d4e494b0aee5702b1ed1ca147685c29ad27ef226928ab";

    /** Verifies both 570-byte XA-A oracle digests and the checked-in E3 vector resource. */
    @Test
    void xaAOracleVectorsMatchExactBytesAndDigests() throws Exception {
        ExecutionSpec spec1 = TestFixtures.xaASpec(List.of("one", "\u4e8c"));
        byte[] bytes1 = ExecutionCodec.encodeSpec(spec1);
        assertEquals(570, bytes1.length);
        assertEquals(ORACLE_AS_SPECIFIED, ExecutionDigests.spec(spec1));
        assertEquals(ORACLE_AS_SPECIFIED, ExecutionDigests.spec(spec1));
        assertEquals(spec1, ExecutionCodec.decodeSpec(bytes1));

        ExecutionSpec spec2 = TestFixtures.xaASpec(List.of("\u4e8c", "one"));
        byte[] bytes2 = ExecutionCodec.encodeSpec(spec2);
        assertEquals(570, bytes2.length);
        assertEquals(ORACLE_REVERSED_ARGV, ExecutionDigests.spec(spec2));
        assertEquals(spec2, ExecutionCodec.decodeSpec(bytes2));

        try (InputStream in = getClass().getResourceAsStream("/execution/digests/xa-a-vectors.json")) {
            assertTrue(in != null, "Missing E3 vector resource");
            String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(json.contains(ORACLE_AS_SPECIFIED));
            assertTrue(json.contains(ORACLE_REVERSED_ARGV));
        }
    }

    /** Verifies map insertion order permutation invariance for environmentRefs and inputs (XA-A). */
    @Test
    void mapInsertionOrderDoesNotAffectDigest() {
        FileRef fA = new FileRef(TestFixtures.WORKSPACE, Area.WORKSPACE, List.of("a.txt"));
        FileRef fB = new FileRef(TestFixtures.WORKSPACE, Area.WORKSPACE, List.of("b.txt"));
        BlobRef bA = new BlobRef("sha256", TestFixtures.ABC_SHA256, 3L);
        BlobRef bB = new BlobRef("sha256", "9".repeat(64), 5L);

        Map<FileRef, BlobRef> inputs1 = new LinkedHashMap<>();
        inputs1.put(fA, bA);
        inputs1.put(fB, bB);
        Map<FileRef, BlobRef> inputs2 = new LinkedHashMap<>();
        inputs2.put(fB, bB);
        inputs2.put(fA, bA);

        Map<String, String> env1 = new LinkedHashMap<>();
        env1.put("ALPHA", "ref-1");
        env1.put("BETA", "ref-2");
        Map<String, String> env2 = new LinkedHashMap<>();
        env2.put("BETA", "ref-2");
        env2.put("ALPHA", "ref-1");

        FileRef cwd = new FileRef(TestFixtures.WORKSPACE, Area.WORKSPACE, List.of());
        ToolRef tool = new ToolRef("echo", TestFixtures.TOOL_DIGEST);

        ExecutionSpec s1 = new ExecutionSpec(
                TestFixtures.EXEC_E9, TestFixtures.WORKSPACE,
                new Command(tool, List.of("one"), cwd, env1, InputMode.CLOSED, Optional.empty()),
                inputs1, TestFixtures.EMPTY_RESOURCES, new OutputPolicy(1024L, Overflow.GAP),
                List.of(), ExecutionMode.SANDBOX_REQUIRED, Duration.ofSeconds(30), Duration.ofMinutes(5));
        ExecutionSpec s2 = new ExecutionSpec(
                TestFixtures.EXEC_E9, TestFixtures.WORKSPACE,
                new Command(tool, List.of("one"), cwd, env2, InputMode.CLOSED, Optional.empty()),
                inputs2, TestFixtures.EMPTY_RESOURCES, new OutputPolicy(1024L, Overflow.GAP),
                List.of(), ExecutionMode.SANDBOX_REQUIRED, Duration.ofSeconds(30), Duration.ofMinutes(5));

        assertEquals(ExecutionDigests.spec(s1), ExecutionDigests.spec(s2));
    }

    /** Verifies changing any single execution effect yields a distinct SHA-256 digest (XA-A, XA-P). */
    @Test
    void independentFieldMutationsProduceDistinctDigests() {
        ExecutionSpec base = TestFixtures.xaASpec(List.of("one", "\u4e8c"));
        String baseDigest = ExecutionDigests.spec(base);

        // Changed argument
        assertNotEquals(baseDigest, ExecutionDigests.spec(TestFixtures.xaASpec(List.of("two", "\u4e8c"))));
        // Changed order
        assertNotEquals(baseDigest, ExecutionDigests.spec(TestFixtures.xaASpec(List.of("\u4e8c", "one"))));
        // Changed mode
        ExecutionSpec diffMode = new ExecutionSpec(
                base.executionId(), base.workspace(), base.command(), base.inputs(),
                base.resources(), base.output(), base.artifacts(), ExecutionMode.LOCAL_TRUSTED,
                base.queueTimeout(), base.runTimeout());
        assertNotEquals(baseDigest, ExecutionDigests.spec(diffMode));
        // Changed script reference
        Command withScript = new Command(
                base.command().tool(), base.command().argv(), base.command().cwd(),
                base.command().environmentRefs(), base.command().stdin(),
                Optional.of(new BlobRef("sha256", TestFixtures.ABC_SHA256, 3L)));
        ExecutionSpec diffScript = new ExecutionSpec(
                base.executionId(), base.workspace(), withScript, base.inputs(),
                base.resources(), base.output(), base.artifacts(), base.mode(),
                base.queueTimeout(), base.runTimeout());
        assertNotEquals(baseDigest, ExecutionDigests.spec(diffScript));
        // Changed output limit
        ExecutionSpec diffOutput = new ExecutionSpec(
                base.executionId(), base.workspace(), base.command(), base.inputs(),
                base.resources(), new OutputPolicy(4096L, Overflow.GAP), base.artifacts(), base.mode(),
                base.queueTimeout(), base.runTimeout());
        assertNotEquals(baseDigest, ExecutionDigests.spec(diffOutput));
        // Changed workspace generation
        WorkspaceRef ws13 = new WorkspaceRef(TestFixtures.TARGET, "w-8", 13L);
        ExecutionSpec diffGen = new ExecutionSpec(
                base.executionId(),
                ws13,
                new Command(
                        base.command().tool(), base.command().argv(),
                        new FileRef(ws13, Area.WORKSPACE, List.of()),
                        Map.of(), InputMode.CLOSED, Optional.empty()),
                Map.of(new FileRef(ws13, Area.WORKSPACE, List.of("a.txt")),
                        new BlobRef("sha256", TestFixtures.ABC_SHA256, 3L)),
                base.resources(), base.output(),
                List.of(new ArtifactSpec(
                        "result", new FileRef(ws13, Area.ARTIFACTS, List.of("reports", "result.xml")),
                        "application/xml", 1024L, true)),
                base.mode(), base.queueTimeout(), base.runTimeout());
        assertNotEquals(baseDigest, ExecutionDigests.spec(diffGen));
    }

    /** Verifies codec round-trip across all domains and strict rejection of malformed encodings (XA-P). */
    @Test
    void codecRoundTripsAllDomainsAndRejectsMalformedPayloads() {
        Instant now = Instant.ofEpochMilli(1_700_000_000_000L);
        ExecutionEvent ev = new ExecutionEvent(
                1, TestFixtures.EXEC_E9, 1L, "ev-1", now, "corr-1",
                Optional.empty(), new Cursor("ignored-on-store"), new Changed(Phase.QUEUED));
        byte[] encodedEv = ExecutionCodec.encodeEvent(ev);
        ExecutionEvent decodedEv = ExecutionCodec.decodeEvent(encodedEv);
        assertEquals(new Cursor(""), decodedEv.cursor());
        assertEquals(ev.detail(), decodedEv.detail());

        // Trailing bytes rejected.
        byte[] trailing = Arrays.copyOf(encodedEv, encodedEv.length + 1);
        assertThrows(IllegalArgumentException.class, () -> ExecutionCodec.decodeEvent(trailing));

        // Unknown Detail discriminant rejected.
        String evText = new String(encodedEv, StandardCharsets.ISO_8859_1);
        byte[] unknownTag = evText.replace("Changed", "BogusXX").getBytes(StandardCharsets.ISO_8859_1);
        assertThrows(IllegalArgumentException.class, () -> ExecutionCodec.decodeEvent(unknownTag));

        // Truncated event rejected.
        byte[] truncated = Arrays.copyOf(encodedEv, encodedEv.length - 4);
        assertThrows(IllegalArgumentException.class, () -> ExecutionCodec.decodeEvent(truncated));

        // Receipt, snapshot, manifest, transfer round-trips.
        ExecutionReceipt receipt = new ExecutionReceipt(
                "rcpt-1", 1L, TestFixtures.EXEC_E9, ExecutionDigests.spec(TestFixtures.xaASpec(List.of("one", "\u4e8c"))),
                TestFixtures.WORKSPACE, TestFixtures.POLICY_DIGEST, Optional.of(now), now.plusSeconds(1),
                Outcome.SUCCEEDED, OptionalInt.of(0), OptionalInt.empty(), TestFixtures.emptyChannels(),
                List.of(), List.of(), Cleanup.CLEAN, Optional.empty(), TestFixtures.EVIDENCE_DIGEST);
        assertEquals(receipt, ExecutionCodec.decodeReceipt(ExecutionCodec.encodeReceipt(receipt)));

        ExecutionSnapshot snap = new ExecutionSnapshot(
                TestFixtures.EXEC_E9, 2L, Phase.RECORDED, Observation.OBSERVED,
                Optional.empty(), new Cursor(""), Optional.of(receipt));
        assertEquals(snap, ExecutionCodec.decodeSnapshot(ExecutionCodec.encodeSnapshot(snap)));

        ArtifactManifest manifest = new ArtifactManifest(
                "art-1", 1L, TestFixtures.EXEC_E9, "result", "application/xml",
                new BlobRef("sha256", TestFixtures.ABC_SHA256, 3L), "orig", "auth", now.plusSeconds(60), true);
        assertEquals(manifest, ExecutionCodec.decodeManifest(ExecutionCodec.encodeManifest(manifest)));

        TransferSpec tx = new TransferSpec(
                TestFixtures.WORKSPACE, Direction.UPLOAD,
                new FileRef(TestFixtures.WORKSPACE, Area.WORKSPACE, List.of("a.txt")),
                new BlobRef("sha256", TestFixtures.ABC_SHA256, 3L), now.plusSeconds(60));
        assertEquals(tx, ExecutionCodec.decodeTransfer(ExecutionCodec.encodeTransfer(tx)));
    }
}
