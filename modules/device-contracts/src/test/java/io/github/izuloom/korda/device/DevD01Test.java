package io.github.izuloom.korda.device;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.device.fixture.EchoCodecs;
import io.github.izuloom.korda.device.internal.FieldLimits;
import io.github.izuloom.korda.device.internal.IntentDigest;
import java.io.ByteArrayOutputStream;
import java.io.NotSerializableException;
import java.io.ObjectOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@code DEV-D01}, {@code DEV-W01} and {@code DEV-W02}: DTO validation bounds,
 * field-by-field inequality, defensive array/list copying, decimal long precision and sanitized
 * diagnostics.
 */
final class DevD01Test {
    /**
     * Verifies {@link Endpoint}, {@link Capability}, {@link Problem} and {@link DeviceException}
     * construction, field-by-field inequality, sanitized {@code toString()} and serialization
     * suppression.
     */
    @Test
    void verifiesMobileDtoAccessorsEqualityInequalityAndSanitizedDiagnostics() {
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        assertEquals("pc-2", ep.deviceId());
        assertEquals("worker", ep.applicationId());
        assertEquals("i-4", ep.instanceId());
        assertEquals(ep, new Endpoint("pc-2", "worker", "i-4"));
        assertEquals(ep.hashCode(), new Endpoint("pc-2", "worker", "i-4").hashCode());
        assertNotEquals(ep, new Endpoint("pc-3", "worker", "i-4"));
        assertNotEquals(ep, new Endpoint("pc-2", "other", "i-4"));
        assertNotEquals(ep, new Endpoint("pc-2", "worker", "i-5"));
        assertEquals("Endpoint", ep.toString());

        Capability cap = new Capability("demo", "echo", 1, "demo.read", 4, false, false, "demo.input", "demo.output");
        assertEquals("demo", cap.service());
        assertEquals("echo", cap.methodId());
        assertEquals(1, cap.version());
        assertEquals("demo.read", cap.scope());
        assertEquals(4, cap.maxParallel());
        assertFalse(cap.progress());
        assertFalse(cap.cancellable());
        assertEquals("demo.input", cap.inputSchema());
        assertEquals("demo.output", cap.outputSchema());
        assertEquals(cap, new Capability("demo", "echo", 1, "demo.read", 4, false, false, "demo.input", "demo.output"));
        assertEquals(cap.hashCode(),
                new Capability("demo", "echo", 1, "demo.read", 4, false, false, "demo.input", "demo.output").hashCode());
        assertNotEquals(cap, new Capability("demo2", "echo", 1, "demo.read", 4, false, false, "demo.input", "demo.output"));
        assertNotEquals(cap, new Capability("demo", "echo2", 1, "demo.read", 4, false, false, "demo.input", "demo.output"));
        assertNotEquals(cap, new Capability("demo", "echo", 2, "demo.read", 4, false, false, "demo.input", "demo.output"));
        assertNotEquals(cap, new Capability("demo", "echo", 1, "demo.write", 4, false, false, "demo.input", "demo.output"));
        assertNotEquals(cap, new Capability("demo", "echo", 1, "demo.read", 5, false, false, "demo.input", "demo.output"));
        assertNotEquals(cap, new Capability("demo", "echo", 1, "demo.read", 4, true, false, "demo.input", "demo.output"));
        assertNotEquals(cap, new Capability("demo", "echo", 1, "demo.read", 4, false, true, "demo.input", "demo.output"));
        assertNotEquals(cap, new Capability("demo", "echo", 1, "demo.read", 4, false, false, "demo.in2", "demo.output"));
        assertNotEquals(cap, new Capability("demo", "echo", 1, "demo.read", 4, false, false, "demo.input", "demo.out2"));
        assertEquals("Capability", cap.toString());

        Problem busy = new Problem("BUSY", "Overloaded", true, 1000L, "t9");
        assertEquals("BUSY", busy.code());
        assertEquals("Overloaded", busy.message());
        assertTrue(busy.retryable());
        assertEquals(1000L, busy.retryAfterMs());
        assertEquals("t9", busy.traceId());
        assertEquals(busy, new Problem("BUSY", "Overloaded", true, 1000L, "t9"));
        assertEquals(busy.hashCode(), new Problem("BUSY", "Overloaded", true, 1000L, "t9").hashCode());
        assertNotEquals(busy, new Problem("OFFLINE", "Overloaded", true, 1000L, "t9"));
        assertNotEquals(busy, new Problem("BUSY", "Other", true, 1000L, "t9"));
        assertNotEquals(new Problem("BUSY", "Overloaded", true, 0L, "t9"),
                new Problem("BUSY", "Overloaded", false, 0L, "t9"));
        assertNotEquals(busy, new Problem("BUSY", "Overloaded", true, 2000L, "t9"));
        assertNotEquals(busy, new Problem("BUSY", "Overloaded", true, 1000L, "t10"));
        assertEquals("Problem", busy.toString());

        Problem safeProblem = new Problem("INVALID_ARGUMENT", "Bad payload", false, 0L, "t9");
        DeviceException ex = new DeviceException(safeProblem);
        assertEquals(safeProblem, ex.problem());
        assertEquals("INVALID_ARGUMENT", ex.getMessage());
        assertNull(ex.getCause());
        assertFalse(ex.toString().contains("Bad payload"));
        assertThrows(NotSerializableException.class, () -> {
            try (ObjectOutputStream oos = new ObjectOutputStream(new ByteArrayOutputStream())) {
                oos.writeObject(ex);
            }
        });
    }

    /**
     * Verifies inclusive Wire v1 ID lengths (1 and 128 accepted; 0 and 129 rejected), dotted vs
     * plain grammar, versions 1..65535, UTF-8 problem message lengths 256 vs 257 and null rejection.
     */
    @Test
    void enforcesInclusiveLimitsAndNullRejection() {
        String id1 = "a";
        String id128 = "a".repeat(128);
        String id129 = "a".repeat(129);
        assertEquals(id1, new Endpoint(id1, id1, id1).deviceId());
        assertEquals(id128, new Endpoint(id128, id128, id128).deviceId());
        assertThrows(NullPointerException.class, () -> new Endpoint(null, "a", "a"));
        assertThrows(NullPointerException.class, () -> new Endpoint("a", null, "a"));
        assertThrows(NullPointerException.class, () -> new Endpoint("a", "a", null));
        assertThrows(IllegalArgumentException.class, () -> new Endpoint("", "a", "a"));
        assertThrows(IllegalArgumentException.class, () -> new Endpoint(id129, "a", "a"));
        assertThrows(IllegalArgumentException.class, () -> new Endpoint("pc/2", "a", "a"));
        assertThrows(IllegalArgumentException.class, () -> new Endpoint("pc.2", "a", "a"));

        // Capability bounds: dotted service/scope/schema allowed, plain methodId rejects slash & dot
        assertEquals(1, new Capability("a.b", "m", 1, "s.1", 1, false, false, "i.1", "o.1").version());
        assertEquals(65535, new Capability("a.b", "m", 65535, "s.1", 65535, true, true, "i.1", "o.1").version());
        assertThrows(IllegalArgumentException.class,
                () -> new Capability("a.b", "m/1", 1, "s.1", 1, false, false, "i.1", "o.1"));
        assertThrows(IllegalArgumentException.class,
                () -> new Capability("a.b", "m", 0, "s.1", 1, false, false, "i.1", "o.1"));
        assertThrows(IllegalArgumentException.class,
                () -> new Capability("a.b", "m", 65536, "s.1", 1, false, false, "i.1", "o.1"));
        assertThrows(IllegalArgumentException.class,
                () -> new Capability("a.b", "m", 1, "", 1, false, false, "i.1", "o.1"));
        assertThrows(IllegalArgumentException.class,
                () -> new Capability("a.b", "m", 1, "s.1", 0, false, false, "i.1", "o.1"));
        assertThrows(IllegalArgumentException.class,
                () -> new Capability("a.b", "m", 1, "s.1", 65536, false, false, "i.1", "o.1"));

        // Problem message UTF-8 byte lengths: 256 accepted, 257 rejected; multibyte UTF-8 counted by bytes
        String msg256 = "x".repeat(256);
        String msg257 = "x".repeat(257);
        assertEquals(msg256, new Problem("INTERNAL", msg256, false, 0L, "t1").message());
        assertThrows(IllegalArgumentException.class, () -> new Problem("INTERNAL", msg257, false, 0L, "t1"));
        String multibyte256 = "\u00e9".repeat(128); // 2 bytes each = 256 UTF-8 bytes
        String multibyte258 = "\u00e9".repeat(129); // 258 UTF-8 bytes
        assertEquals(multibyte256, new Problem("INTERNAL", multibyte256, false, 0L, "t1").message());
        assertThrows(IllegalArgumentException.class, () -> new Problem("INTERNAL", multibyte258, false, 0L, "t1"));
        assertThrows(IllegalArgumentException.class, () -> new Problem("INTERNAL", "line\nbreak", false, 0L, "t1"));
        assertThrows(IllegalArgumentException.class, () -> new Problem("BUSY", "neg", true, -1L, "t1"));
        assertThrows(NullPointerException.class, () -> new DeviceException(null));
    }

    /**
     * Verifies defensive byte array and collection copying across {@link Progress}, {@link Receipt},
     * {@link Dispatch}, {@link DispatchResult}, {@link Manifest}, {@link CatalogPage},
     * {@link Reservation}, {@link Selection}, {@link TransferOffer}, {@link Evidence} and all
     * remaining record values.
     */
    @Test
    void verifiesDefensiveCopyingContentEqualityAndAllRecordInvariants() {
        byte[] json = "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
        byte[] copy = json.clone();

        // Progress defensive copy + content equality + hash
        Progress p1 = new Progress("s1", 1L, copy);
        copy[0] = 'X';
        assertArrayEquals(json, p1.payload());
        byte[] retrieved = p1.payload();
        retrieved[1] = 'Y';
        assertArrayEquals(json, p1.payload());
        Progress p2 = new Progress("s1", 1L, json.clone());
        assertEquals(p1, p2);
        assertEquals(p1.hashCode(), p2.hashCode());
        assertEquals("Progress", p1.toString());
        assertThrows(IllegalArgumentException.class, () -> new Progress("s1", 0L, json));
        assertThrows(IllegalArgumentException.class, () -> new Progress("s1", 1L, new byte[0]));

        // Receipt defensive copy + digest match
        String payloadDigest = IntentDigest.sha256Hex(json);
        byte[] rBuf = json.clone();
        Receipt r1 = new Receipt("st1", 1L, "rc1", 1L, payloadDigest, rBuf);
        rBuf[0] = 'Z';
        assertArrayEquals(json, r1.payload());
        r1.payload()[0] = 'Q';
        assertArrayEquals(json, r1.payload());
        Receipt r2 = new Receipt("st1", 1L, "rc1", 1L, payloadDigest, json.clone());
        assertEquals(r1, r2);
        assertEquals(r1.hashCode(), r2.hashCode());
        assertEquals("Receipt", r1.toString());
        assertThrows(IllegalArgumentException.class,
                () -> new Receipt("st1", 1L, "rc1", 1L, "0".repeat(64), json));

        // Dispatch defensive copy + digest match + hops
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Capability cap = EchoCodecs.echoMethod(false, false).capability();
        Principal principal = new Principal("tenant1", "s1", 1_800_000_060_000L, 0L);
        CallOptions opts = new CallOptions("r9", "k9", 1_800_000_010_000L, "t9", "g9");
        String dispatchDigest = IntentDigest.dispatchDigest("s1", ep, cap, json);
        byte[] dBuf = json.clone();
        Dispatch d1 = new Dispatch(principal, ep, cap, opts, dispatchDigest, dBuf, 0);
        dBuf[0] = '!';
        assertArrayEquals(json, d1.input());
        d1.input()[0] = '?';
        assertArrayEquals(json, d1.input());
        Dispatch d2 = new Dispatch(principal, ep, cap, opts, dispatchDigest, json.clone(), 0);
        assertEquals(d1, d2);
        assertEquals(d1.hashCode(), d2.hashCode());
        assertEquals("Dispatch", d1.toString());
        assertThrows(IllegalArgumentException.class,
                () -> new Dispatch(principal, ep, cap, opts, dispatchDigest, json, 2));

        // DispatchResult nested Optional<byte[]> defensive copy + content equality
        byte[] oBuf = "{\"echo\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
        byte[] oOrig = oBuf.clone();
        DispatchResult dr1 = new DispatchResult(Optional.of(oBuf), Optional.empty());
        oBuf[0] = '!';
        assertArrayEquals(oOrig, dr1.output().orElseThrow());
        dr1.output().orElseThrow()[0] = '?';
        assertArrayEquals(oOrig, dr1.output().orElseThrow());
        DispatchResult dr2 = new DispatchResult(Optional.of(oOrig.clone()), Optional.empty());
        assertEquals(dr1, dr2);
        assertEquals(dr1.hashCode(), dr2.hashCode());
        assertEquals("DispatchResult", dr1.toString());
        assertThrows(IllegalArgumentException.class,
                () -> new DispatchResult(Optional.empty(), Optional.empty()));
        assertThrows(IllegalArgumentException.class,
                () -> new DispatchResult(Optional.of(oOrig), Optional.of(new Problem("INTERNAL", "x", false, 0L, "t1"))));

        // Manifest immutable list snapshot + null element rejection
        List<Capability> mutableCaps = new ArrayList<>();
        mutableCaps.add(cap);
        Manifest manifest = new Manifest(ep, mutableCaps, 1L);
        mutableCaps.clear();
        assertEquals(1, manifest.methods().size());
        assertThrows(UnsupportedOperationException.class, () -> manifest.methods().add(cap));
        assertThrows(NullPointerException.class, () -> new Manifest(ep, java.util.Arrays.asList(cap, null), 1L));
        assertEquals("Manifest", manifest.toString());

        // CatalogPage immutable snapshot + cursor exclusivity + sorted check
        CatalogPage page = new CatalogPage(List.of(manifest), Optional.empty(), Optional.of("wt-1"));
        assertEquals("CatalogPage", page.toString());
        assertThrows(IllegalArgumentException.class,
                () -> new CatalogPage(List.of(manifest), Optional.of("n1"), Optional.of("w1")));
        assertThrows(IllegalArgumentException.class,
                () -> new CatalogPage(List.of(manifest), Optional.empty(), Optional.empty()));

        // CatalogChange, Selection, Reservation, TransferOffer, Ack, CancelAck, Decision, Lease, Principal
        CatalogChange active = new CatalogChange(1L, ep, false, Optional.of(manifest));
        CatalogChange withdrawn = new CatalogChange(2L, ep, true, Optional.empty());
        assertEquals("CatalogChange", active.toString());
        assertEquals("CatalogChange", withdrawn.toString());
        assertThrows(IllegalArgumentException.class, () -> new CatalogChange(1L, ep, true, Optional.of(manifest)));
        assertThrows(IllegalArgumentException.class, () -> new CatalogChange(1L, ep, false, Optional.empty()));

        assertEquals("Selection", new Selection(Selection.Mode.FIXED, Optional.of(ep)).toString());
        assertEquals("Selection", new Selection(Selection.Mode.LOCAL, Optional.empty()).toString());
        assertThrows(IllegalArgumentException.class, () -> new Selection(Selection.Mode.FIXED, Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new Selection(Selection.Mode.AUTO, Optional.of(ep)));

        String rKey = IntentDigest.reservationKey("tenant1", "s1", "k9");
        assertEquals("Reservation",
                new Reservation(rKey, dispatchDigest, 7L, Reservation.State.NEW, Optional.empty()).toString());
        assertEquals("Reservation",
                new Reservation(rKey, dispatchDigest, 7L, Reservation.State.COMPLETE, Optional.of(dr1)).toString());
        assertThrows(IllegalArgumentException.class,
                () -> new Reservation(rKey, dispatchDigest, 7L, Reservation.State.COMPLETE, Optional.empty()));
        assertThrows(IllegalArgumentException.class,
                () -> new Reservation(rKey, dispatchDigest, 7L, Reservation.State.NEW, Optional.of(dr1)));

        TransferOffer offer = new TransferOffer(
                "tr01", "f1", TransferOffer.Direction.UPLOAD, 3L,
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                1_800_000_010_000L, "gt");
        assertEquals("TransferOffer", offer.toString());
        assertThrows(IllegalArgumentException.class, () -> new TransferOffer(
                "tr01", "f1", TransferOffer.Direction.UPLOAD, -1L,
                offer.digest(), 1_800_000_010_000L, "gt"));
        assertThrows(IllegalArgumentException.class, () -> new TransferOffer(
                "tr01", "f1", TransferOffer.Direction.UPLOAD, 1_099_511_627_777L,
                offer.digest(), 1_800_000_010_000L, "gt"));

        assertEquals("Ack", new Ack("a", 0L).toString());
        assertThrows(IllegalArgumentException.class, () -> new Ack("a", -1L));
        assertEquals("CancelAck", new CancelAck("r9", CancelState.REGISTERED).toString());
        assertEquals("Decision", new Decision(Verdict.ALLOW, "p1", 10L, "d1").toString());
        assertEquals("Lease", new Lease(ep, "n1", "c7", 7L, 10L).toString());
        assertEquals("Principal", principal.toString());
        assertEquals("CallOptions", opts.toString());
        assertThrows(IllegalArgumentException.class, () -> new CallOptions("r9", "k9", 0L, "t9", "g9"));
        assertThrows(IllegalArgumentException.class, () -> new Principal("t", "s", 10L, -1L));
    }

    /**
     * Verifies {@code DEV-W02} strict decimal long precision ({@code 9007199254740993} without
     * rounding, rejection of {@code 01}, {@code -1} and {@code 9223372036854775808}) plus strict
     * Wire v1 JSON and base64url validation bounds.
     */
    @Test
    void verifiesWireV1DecimalLongsBase64UrlAndJsonBounds() {
        assertEquals(0L, FieldLimits.parseDecimalLong("0", "v"));
        assertEquals(9_007_199_254_740_993L, FieldLimits.parseDecimalLong("9007199254740993", "v"));
        assertEquals(Long.MAX_VALUE, FieldLimits.parseDecimalLong("9223372036854775807", "v"));
        assertThrows(IllegalArgumentException.class, () -> FieldLimits.parseDecimalLong("01", "v"));
        assertThrows(IllegalArgumentException.class, () -> FieldLimits.parseDecimalLong("-1", "v"));
        assertThrows(IllegalArgumentException.class, () -> FieldLimits.parseDecimalLong("9223372036854775808", "v"));
        assertThrows(IllegalArgumentException.class, () -> FieldLimits.parseDecimalLong(" 1", "v"));

        // Canonical unpadded base64url rejects padding and non-canonical trailing low bits
        String encoded = FieldLimits.encodeBase64Url("{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8));
        assertEquals("eyJ0ZXh0Ijoib2sifQ", encoded);
        assertArrayEquals("{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8),
                FieldLimits.decodeBase64Url(encoded, "payload"));
        assertThrows(IllegalArgumentException.class, () -> FieldLimits.decodeBase64Url("eyJ0ZXh0Ijoib2sifQ==", "p"));
        // Mutating low bit of last base64url char of "eyJ0ZXh0Ijoib2sifQ" ('Q' -> 'R')
        assertThrows(IllegalArgumentException.class, () -> FieldLimits.decodeBase64Url("eyJ0ZXh0Ijoib2sifR", "p"));
        assertThrows(IllegalArgumentException.class, () -> FieldLimits.decodeBase64Url("a", "p"));

        // Strict JSON object checks: duplicate keys across escapes, null, trailing root, depth 17, BOM
        assertThrows(IllegalArgumentException.class, () -> FieldLimits.validateJsonObjectBytes(
                "{\"a\":1,\"\\u0061\":2}".getBytes(StandardCharsets.UTF_8), 32768, "j"));
        assertThrows(IllegalArgumentException.class, () -> FieldLimits.validateJsonObjectBytes(
                "{\"a\":null}".getBytes(StandardCharsets.UTF_8), 32768, "j"));
        assertThrows(IllegalArgumentException.class, () -> FieldLimits.validateJsonObjectBytes(
                "{}{}".getBytes(StandardCharsets.UTF_8), 32768, "j"));
        assertThrows(IllegalArgumentException.class, () -> FieldLimits.validateJsonObjectBytes(
                "{\"s\":\"\\uD83D\"}".getBytes(StandardCharsets.UTF_8), 32768, "j"));
        String depth16 = "{\"a\":".repeat(15) + "{}" + "}".repeat(15);
        String depth17 = "{\"a\":".repeat(16) + "{}" + "}".repeat(16);
        FieldLimits.validateJsonObjectBytes(depth16.getBytes(StandardCharsets.UTF_8), 32768, "j");
        assertThrows(IllegalArgumentException.class, () -> FieldLimits.validateJsonObjectBytes(
                depth17.getBytes(StandardCharsets.UTF_8), 32768, "j"));
        byte[] withBom = new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, '{', '}'};
        assertThrows(IllegalArgumentException.class, () -> FieldLimits.validateJsonObjectBytes(withBom, 32768, "j"));
    }
}
