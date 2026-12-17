package io.github.izuloom.korda.workspace;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.workspace.internal.GrantIndex;
import io.github.izuloom.korda.workspace.internal.MappingCodec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Deterministic WS-A framing oracle tests, E3 vector checks, WS-B NFC/reserved-stem/bounds
 * validation, and {@link GrantIndex} longest-prefix attenuation tests.
 */
final class NamespaceTest {
    private static final TargetRef WS_A_TARGET = new TargetRef("pc-2", "worker", "i-4");
    private static final WorkspaceRef WS_A_REF = new WorkspaceRef(WS_A_TARGET, "w-8", 12L);
    private static final String POLICY_ONES = "1".repeat(64);

    /** Verifies all three WS-A byte counts and SHA-256 digests and loads the E3 vector resource. */
    @Test
    void wsADeterministicFramingOraclesAndE3Vectors() throws IOException {
        try (var in = getClass().getResourceAsStream("/contracts/workspace-vectors.json")) {
            assertTrue(in != null, "Missing /contracts/workspace-vectors.json");
            String vectorsJson = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(vectorsJson.contains("WS-A-SLOT"));
            assertTrue(vectorsJson.contains("8fb1a552a88da6347c5f8747207e00d104c4f2603900e95dcb972962df8e15e4"));
            assertTrue(vectorsJson.contains("88c27f5546a756bc8ea0d165ce085dbf25c06347ebe46f48462b52827277020b"));
            assertTrue(vectorsJson.contains("a35921c20a119923b44cc5bf6f3f5a20a39eff84ef5d04f8ed921c9c0bb31d93"));
        }

        // Slot oracle
        byte[] slotPreimage = MappingCodec.encodeSlotPreimage(WS_A_TARGET, "w-8");
        assertEquals(32, slotPreimage.length);
        assertEquals(
                "8fb1a552a88da6347c5f8747207e00d104c4f2603900e95dcb972962df8e15e4",
                MappingCodec.toHex(MappingCodec.sha256(slotPreimage)));

        // Request oracle
        Grant artGrant = new Grant(
                new FileRef(WS_A_REF, Area.ARTIFACTS, List.of()),
                Set.of(Access.EXPORT, Access.READ, Access.WRITE));
        Grant workGrant = new Grant(
                new FileRef(WS_A_REF, Area.WORKSPACE, List.of()),
                Set.of(Access.EXECUTE, Access.READ));

        WorkspaceRequest reqOrderA = new WorkspaceRequest(
                WS_A_REF, List.of(artGrant, workGrant), Duration.ofMillis(600_000L), 1_048_576L, POLICY_ONES);
        WorkspaceRequest reqOrderB = new WorkspaceRequest(
                WS_A_REF, List.of(workGrant, artGrant), Duration.ofMillis(600_000L), 1_048_576L, POLICY_ONES);

        byte[] reqBytesA = MappingCodec.encodeRequest(reqOrderA);
        byte[] reqBytesB = MappingCodec.encodeRequest(reqOrderB);
        assertEquals(319, reqBytesA.length);
        assertArrayEquals(reqBytesA, reqBytesB);
        String reqDigest = MappingCodec.toHex(MappingCodec.sha256(reqBytesA));
        assertEquals("88c27f5546a756bc8ea0d165ce085dbf25c06347ebe46f48462b52827277020b", reqDigest);

        // Canonical round-trip decode preserves fields and generation
        WorkspaceRequest decoded = MappingCodec.decodeRequest(reqBytesA);
        assertEquals(WS_A_REF, decoded.ref());
        assertEquals(Duration.ofMillis(600_000L), decoded.ttl());
        assertEquals(1_048_576L, decoded.quotaBytes());
        assertEquals(POLICY_ONES, decoded.policyDigest());
        assertEquals(Set.copyOf(reqOrderA.grants()), Set.copyOf(decoded.grants()));

        // Policy change yields different digest
        WorkspaceRequest reqDiffPolicy = new WorkspaceRequest(
                WS_A_REF, List.of(artGrant, workGrant), Duration.ofMillis(600_000L), 1_048_576L, "2".repeat(64));
        assertNotEquals(reqDigest, MappingCodec.toHex(MappingCodec.sha256(MappingCodec.encodeRequest(reqDiffPolicy))));

        // Mapping oracle
        List<String> areaIds = List.of("id1", "id2", "id3", "id4", "id5", "id6");
        byte[] mapBytes = MappingCodec.encodeMappingPreimage(reqDigest, "base1", "job1", areaIds);
        assertEquals(258, mapBytes.length);
        String mapDigest = MappingCodec.toHex(MappingCodec.sha256(mapBytes));
        assertEquals("a35921c20a119923b44cc5bf6f3f5a20a39eff84ef5d04f8ed921c9c0bb31d93", mapDigest);

        // Changing any identity changes mapping digest
        assertNotEquals(mapDigest, MappingCodec.mappingDigestHex(
                reqDigest, "base1", "job2", areaIds));
        assertNotEquals(mapDigest, MappingCodec.mappingDigestHex(
                reqDigest, "base1", "job1", List.of("id1", "id2", "id3", "id4", "id5", "id9")));

        // Blob digest of raw ASCII "abc"
        byte[] abc = "abc".getBytes(StandardCharsets.US_ASCII);
        BlobRef blob = new BlobRef("sha256", MappingCodec.toHex(MappingCodec.sha256(abc)), abc.length);
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", blob.digest());
        assertEquals(3L, blob.length());
    }

    /** Verifies WS-B rejected and accepted logical segment cases. */
    @Test
    void wsBSegmentValidationAndReservedNames() {
        List<String> rejectedSingle = List.of(
                "",
                ".",
                "..",
                "a/b",
                "a\\b",
                "C:",
                "\\\\server",
                "COM\u00B9.txt",
                "COM\u00B2",
                "LPT\u00B3.log",
                "NUL.dat",
                "con",
                "PRN   .txt",
                "AUX",
                "CONIN$",
                "CONOUT$",
                "COM1",
                "LPT9.bin",
                "%2f",
                "e\u0301", // decomposed NFD
                "trailing.",
                "trailing ",
                "has\u0000null",
                "has\nnewline",
                "has\u007Fdel",
                "a*b",
                "a?b",
                "a\"b",
                "a<b",
                "a>b",
                "a|b",
                "high" + "\uD800",
                "low" + "\uDC00",
                "a".repeat(256));
        for (String bad : rejectedSingle) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new FileRef(WS_A_REF, Area.WORKSPACE, List.of(bad)),
                    () -> "Expected rejection for segment: " + bad);
        }

        // 65 segments rejected
        List<String> segs65 = new ArrayList<>();
        for (int i = 0; i < 65; i++) {
            segs65.add("s" + i);
        }
        assertThrows(IllegalArgumentException.class, () -> new FileRef(WS_A_REF, Area.WORKSPACE, segs65));

        // > 4096 total UTF-8 bytes including intervening slashes rejected
        List<String> over4096 = new ArrayList<>();
        for (int i = 0; i < 17; i++) {
            over4096.add("a".repeat(250));
        }
        assertThrows(IllegalArgumentException.class, () -> new FileRef(WS_A_REF, Area.WORKSPACE, over4096));

        // Valid 255 ASCII bytes accepted, NFC precomposed café accepted, 64 segments accepted
        FileRef maxSeg = new FileRef(WS_A_REF, Area.WORKSPACE, List.of("a".repeat(255)));
        assertEquals(255, maxSeg.segments().get(0).length());
        FileRef nfc = new FileRef(WS_A_REF, Area.ARTIFACTS, List.of("caf\u00E9", "result.xml"));
        assertEquals(List.of("caf\u00E9", "result.xml"), nfc.segments());
        FileRef segs64 = new FileRef(WS_A_REF, Area.WORKSPACE, segs65.subList(0, 64));
        assertEquals(64, segs64.segments().size());
    }

    /** Verifies WS-B grant trie longest-prefix override, exact segment boundaries, and attenuation. */
    @Test
    void wsBGrantIndexAndAttenuation() {
        Grant parentRw = new Grant(
                new FileRef(WS_A_REF, Area.WORKSPACE, List.of("report")),
                Set.of(Access.READ, Access.WRITE));
        Grant childRo = new Grant(
                new FileRef(WS_A_REF, Area.WORKSPACE, List.of("report", "locked")),
                Set.of(Access.READ));
        GrantIndex index = new GrantIndex(WS_A_REF, List.of(parentRw, childRo));

        // Parent grants READ and WRITE under report/draft.txt
        assertTrue(index.permits(new FileRef(WS_A_REF, Area.WORKSPACE, List.of("report", "draft.txt")), Access.WRITE));
        assertTrue(index.permits(new FileRef(WS_A_REF, Area.WORKSPACE, List.of("report", "draft.txt")), Access.READ));

        // Narrower subtree removes inherited WRITE
        assertTrue(index.permits(new FileRef(WS_A_REF, Area.WORKSPACE, List.of("report", "locked", "a.txt")), Access.READ));
        assertFalse(index.permits(new FileRef(WS_A_REF, Area.WORKSPACE, List.of("report", "locked", "a.txt")), Access.WRITE));

        // Prefix string "report" never grants sibling "reports"
        assertFalse(index.permits(new FileRef(WS_A_REF, Area.WORKSPACE, List.of("reports")), Access.READ));
        assertFalse(index.permits(new FileRef(WS_A_REF, Area.WORKSPACE, List.of("reports", "a.txt")), Access.READ));

        // Different area or generation is denied
        assertFalse(index.permits(new FileRef(WS_A_REF, Area.ARTIFACTS, List.of("report")), Access.READ));
        WorkspaceRef nextGen = new WorkspaceRef(WS_A_TARGET, "w-8", 13L);
        assertFalse(index.permits(new FileRef(nextGen, Area.WORKSPACE, List.of("report")), Access.READ));

        // Attenuation rules
        Instant t1 = Instant.ofEpochMilli(1_800_000_600_000L);
        CallContext authority = new CallContext("u1", Set.of("s1", "s2"), "t1", "r1", t1, "k1");
        assertTrue(GrantIndex.isAttenuation(authority, new CallContext("u1", Set.of("s1"), "t2", "r2", t1.minusMillis(1000), "k2")));
        assertFalse(GrantIndex.isAttenuation(authority, new CallContext("u2", Set.of("s1"), "t2", "r2", t1, "k2")));
        assertFalse(GrantIndex.isAttenuation(authority, new CallContext("u1", Set.of(), "t2", "r2", t1, "k2")));
        assertFalse(GrantIndex.isAttenuation(authority, new CallContext("u1", Set.of("s1", "s3"), "t2", "r2", t1, "k2")));
        assertFalse(GrantIndex.isAttenuation(authority, new CallContext("u1", Set.of("s1"), "t2", "r2", t1.plusMillis(1000), "k2")));
    }
}
