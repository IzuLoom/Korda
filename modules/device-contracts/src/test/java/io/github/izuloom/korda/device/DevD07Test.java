package io.github.izuloom.korda.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.device.fixture.EchoCodecs;
import io.github.izuloom.korda.device.fixture.InMemoryAuthority;
import io.github.izuloom.korda.device.fixture.TestClock;
import io.github.izuloom.korda.device.fixture.WireV1Codec;
import io.github.izuloom.korda.device.internal.IntentDigest;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@code DEV-D07}: exact 69-byte dispatch digest and 23-byte reservation key
 * preimages, all ten canonical Wire v1 transcript and control vector byte counts and SHA-256
 * hashes, route resolution before approval with no fallback, and second-hop {@code STALE_ROUTE}.
 */
final class DevD07Test {
    /**
     * Verifies the 69-byte eight-field dispatch digest preimage, 23-byte three-field reservation
     * key preimage, single-byte input sensitivity and invariance under delivery metadata swaps.
     */
    @Test
    void matchesDesign69ByteDispatchAnd23ByteReservationDigestVectors() {
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Capability cap = EchoCodecs.echoMethod(false, false).capability();
        byte[] input = "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8);

        byte[] preimage = IntentDigest.dispatchPreimage("s1", ep, cap, input);
        assertEquals(69, preimage.length);
        String digest = IntentDigest.dispatchDigest("s1", ep, cap, input);
        assertEquals("cc5ea06e1bb774726b870973dcc6b0d14dc8f572d39f426d790be842f5293179", digest);

        // One-byte payload mutation changes digest
        byte[] mutated = "{\"text\":\"oK\"}".getBytes(StandardCharsets.UTF_8);
        assertNotEquals(digest, IntentDigest.dispatchDigest("s1", ep, cap, mutated));

        // Swapping delivery metadata (requestId, traceId, grantRef, deadlineMs, epoch, hops) keeps digest identical
        Principal p = new Principal("tenant1", "s1", 1_800_000_060_000L, 0L);
        Dispatch d0 = new Dispatch(
                p, ep, cap, new CallOptions("r9", "k9", 1_800_000_010_000L, "t9", "g9"), digest, input, 0);
        Dispatch d1 = new Dispatch(
                p, ep, cap, new CallOptions("r99", "k9", 1_800_000_020_000L, "t99", "g99"), digest, input, 1);
        assertEquals(d0.digest(), d1.digest());

        // 23-byte three-field reservation key preimage matches Design hex & SHA-256
        byte[] keyPreimage = IntentDigest.reservationKeyPreimage("tenant1", "s1", "k9");
        assertEquals(23, keyPreimage.length);
        assertEquals("0000000774656e616e7431000000027331000000026b39", HexFormat.of().formatHex(keyPreimage));
        assertEquals("0d45d33117450740fd787cb7366ad0301250c025f8288e21cf79e20e7fb44452",
                IntentDigest.reservationKey("tenant1", "s1", "k9"));
    }

    /**
     * Reproduces all five minimum Wire v1 transcript lines, the extended Registered line, and all
     * four control vectors from pure Java and checks exact octet lengths and SHA-256 digests
     * against both Design and {@code src/test/resources/v1/}.
     *
     * @throws Exception if test vector resources cannot be read
     */
    @Test
    void reproducesAllTenCanonicalWireV1TranscriptAndControlVectors() throws Exception {
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Capability echo = EchoCodecs.echoMethod(false, false).capability();
        Manifest manifest = new Manifest(ep, List.of(echo), 1L);

        byte[] register = WireV1Codec.encodeRegister(1, 1, manifest, 65_536, List.of());
        byte[] registered = WireV1Codec.encodeRegistered("c7", 7L, 65_536, 10_000L, 30_000L, 1L, null, null);
        byte[] invoke = WireV1Codec.encodeInvoke(
                "c7", 7L, "down", "r9", ep, echo, 1_800_000_010_000L, "k9", "t9", "g9",
                "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8));
        byte[] accepted = WireV1Codec.encodeAccepted("c7", 7L, "down", "r9", "RESERVED");
        byte[] result = WireV1Codec.encodeResult(
                "c7", 7L, "down", "r9", "{\"echo\":\"ok\"}".getBytes(StandardCharsets.UTF_8));
        byte[] registeredExt = WireV1Codec.encodeRegistered(
                "c7", 7L, 65_536, 10_000L, 30_000L, 1L, "n1", 1_800_000_030_000L);

        assertVector(register, 344, "8b2c6fbbaeaf2189b6f29954b8871c6b9a9f6b86a0de6a094551c128093e22e2");
        assertVector(registered, 129, "556efa7ab737b8e5297357e4ceca69d1ff868ff9b534eefeaa32730ed9706341");
        assertVector(invoke, 324, "b59a4105976699501e9cbdde76921c32cd69f0db40b5456bc7b24fbae40bd4d8");
        assertVector(accepted, 112, "76a6b1dd5c88e8b43a3adb1639d06533521289ca5dd2c5f2cab27832d80408d3");
        assertVector(result, 122, "6c6095b2cc48888bce6f6ae2ad9629b73e1f5a888c8661f67315e146eda03d61");
        assertVector(registeredExt, 179, "7355c11b64106625dc45bd8fb50b09a3119cd479a61a67e4a160ba16ec477e1a");

        List<String> transcriptLines = readLines("/v1/transcript-vectors.jsonl");
        assertEquals(6, transcriptLines.size());
        assertEquals(transcriptLines.get(0), new String(register, StandardCharsets.UTF_8));
        assertEquals(transcriptLines.get(1), new String(registered, StandardCharsets.UTF_8));
        assertEquals(transcriptLines.get(2), new String(invoke, StandardCharsets.UTF_8));
        assertEquals(transcriptLines.get(3), new String(accepted, StandardCharsets.UTF_8));
        assertEquals(transcriptLines.get(4), new String(result, StandardCharsets.UTF_8));
        assertEquals(transcriptLines.get(5), new String(registeredExt, StandardCharsets.UTF_8));

        // Control vectors: Resume, Snapshot, TransferOffer, TransferReady
        byte[] resume = WireV1Codec.encodeResume("c7", 7L, List.of(new Ack("a", 1L), new Ack("z", 0L)), 1L);
        byte[] snapshot = WireV1Codec.encodeSnapshot("c7", 7L, 1L, List.of(new Ack("a", 2L), new Ack("z", 0L)), false);
        TransferOffer offer = new TransferOffer(
                "tr01", "f1", TransferOffer.Direction.UPLOAD, 3L,
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                1_800_000_010_000L, "gt");
        byte[] xferOffer = WireV1Codec.encodeTransferOffer("c7", 7L, offer);
        byte[] xferReady = WireV1Codec.encodeTransferReady("c7", 7L, offer, 4_194_304L);

        assertVector(resume, 144, "7f327bece12f0747dcdffdd17ec5814f6171d97c6629406961285427ec801146");
        assertVector(snapshot, 170, "c8ddead3f22aeb7eacbea7180e93b7d41c0b1b1f40c6937a0d9662922b49875c");
        assertVector(xferOffer, 277, "fc3349a00cc52f616d773eb03fb82507f667bc6d5110542fbb0c24e03b92bf8f");
        assertVector(xferReady, 299, "8d9e798b8cf896abbcf27e31cab10557e5adcee70e05f0ad1949fbf0040a60b6");

        List<String> controlLines = readLines("/v1/control-vectors.jsonl");
        assertEquals(4, controlLines.size());
        assertEquals(controlLines.get(0), new String(resume, StandardCharsets.UTF_8));
        assertEquals(controlLines.get(1), new String(snapshot, StandardCharsets.UTF_8));
        assertEquals(controlLines.get(2), new String(xferOffer, StandardCharsets.UTF_8));
        assertEquals(controlLines.get(3), new String(xferReady, StandardCharsets.UTF_8));
    }

    /**
     * Verifies route resolution across {@code LOCAL}, {@code FIXED} and {@code AUTO}, no fallback
     * after disconnect, and {@code STALE_ROUTE} rejection when attempting a second relay hop.
     */
    @Test
    void fixesRouteBeforeApprovalAndRejectsSecondRelayHopWithStaleRoute() {
        TestClock clock = new TestClock();
        InMemoryAuthority auth = new InMemoryAuthority(clock);
        Principal caller = new Principal("tenant1", "s1", clock.wallMs() + 60_000L, 0L);
        Capability cap = EchoCodecs.echoMethod(false, false).capability();
        Endpoint pc2 = new Endpoint("pc-2", "worker", "i-4");
        Endpoint pc10 = new Endpoint("pc-10", "worker", "i-4");

        Lease l2 = auth.claim("tenant1", pc2, "n1", "c2", 30_000L).toCompletableFuture().join();
        Lease l10 = auth.claim("tenant1", pc10, "n2", "c10", 30_000L).toCompletableFuture().join();
        auth.publish(caller, l2, new Manifest(pc2, List.of(cap), 1L)).toCompletableFuture().join();
        auth.publish(caller, l10, new Manifest(pc10, List.of(cap), 1L)).toCompletableFuture().join();

        assertEquals(pc2, auth.resolve(caller, Optional.of(l2), new Selection(Selection.Mode.LOCAL, Optional.empty()), cap)
                .toCompletableFuture().join());
        assertEquals(pc2, auth.resolve(caller, Optional.empty(), new Selection(Selection.Mode.FIXED, Optional.of(pc2)), cap)
                .toCompletableFuture().join());
        Endpoint autoChosen = auth.resolve(caller, Optional.empty(), new Selection(Selection.Mode.AUTO, Optional.empty()), cap)
                .toCompletableFuture().join();
        assertEquals(pc10, autoChosen); // ASCII: "pc-10" < "pc-2"

        // Disconnect selected target -> FIXED lookup fails OFFLINE, no fallback to pc-2
        assertTrue(auth.withdraw("tenant1", l10).toCompletableFuture().join());
        CompletionException offline = assertThrows(CompletionException.class, () -> auth.resolve(
                caller, Optional.empty(), new Selection(Selection.Mode.FIXED, Optional.of(autoChosen)), cap)
                .toCompletableFuture().join());
        assertEquals("OFFLINE", ((DeviceException) offline.getCause()).problem().code());

        // Second relay hop (hops=1 already) throws STALE_ROUTE
        byte[] input = "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
        String dig = IntentDigest.dispatchDigest("s1", pc2, cap, input);
        CallOptions opts = new CallOptions("r9", "k9", clock.wallMs() + 10_000L, "t9", "g9");
        Dispatch hop0 = new Dispatch(caller, pc2, cap, opts, dig, input, 0);
        Dispatch hop1 = IntentDigest.advanceRelayHop(hop0);
        assertEquals(1, hop1.hops());
        DeviceException stale = assertThrows(DeviceException.class, () -> IntentDigest.advanceRelayHop(hop1));
        assertEquals("STALE_ROUTE", stale.problem().code());
        assertTrue(stale.problem().retryable());
        assertEquals(1000L, stale.problem().retryAfterMs());
    }

    /**
     * Asserts exact UTF-8 byte count and lowercase SHA-256 hex digest of an encoded vector.
     *
     * @param bytes encoded wire bytes
     * @param expectedBytes exact expected octet length
     * @param expectedSha256 expected lowercase SHA-256 hex string
     */
    private static void assertVector(byte[] bytes, int expectedBytes, String expectedSha256) {
        assertEquals(expectedBytes, bytes.length);
        assertEquals(expectedSha256, IntentDigest.sha256Hex(bytes));
    }

    /**
     * Reads all non-empty UTF-8 lines from a classpath resource.
     *
     * @param resource classpath resource path
     * @return immutable list of lines
     * @throws Exception if the resource cannot be read
     */
    private List<String> readLines(String resource) throws Exception {
        try (var in = getClass().getResourceAsStream(resource)) {
            assertTrue(in != null, "Missing resource: " + resource);
            try (var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                return reader.lines().filter(l -> !l.isEmpty()).toList();
            }
        }
    }
}
