package io.github.izuloom.korda.signalr.internal.wire.pack;

import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.F12_FRAMED;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.asList;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.asMap;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.concat;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.expectedReferenceMessage;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.frameBinary;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.fromHex;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.guarded;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.loadWireFCases;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.sha256Hex;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyReadResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.HubProtocol;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireErrorCode;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import io.github.izuloom.korda.signalr.spi.Format;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies SR-WIRE W12 (fragmentation, detach, and deterministic fuzzing), SR-P11 exact framed limits, SR-C02
 * two-JVM universal-buffer parity without global property mutation, and SR-P12 corruption negative controls.
 */
final class FramingPackIntegrationTest {

    private final MessagePackBodyCodec codec = MessagePackBodyCodec.instance();

    /**
     * W12: exercises handshake-to-MessagePack switching, 1-byte and two-part splits across all buffer kinds,
     * recoverable detach via {@link WireDecoder#discardPartialOnDetach()}, exact inbound/outbound byte limits,
     * and deterministic seeded mutations disconnecting at every offset.
     *
     * @throws IOException if {@code wire-f-cases.json} cannot be read
     */
    @Test
    void disconnectAndFuzz() throws IOException {
        Map<String, Object> root = loadWireFCases();

        // 1. Handshake (messagepack v1 and v2) coalesced with F01 + F12 across 1-byte chunks.
        for (int version : new int[] { 1, 2 }) {
            byte[] hs = ("{\"protocol\":\"messagepack\",\"version\":" + version + "}\u001E")
                    .getBytes(StandardCharsets.UTF_8);
            byte[] f01 = fromHex("0e960180a169a44563686f91a16190");
            byte[] stream = concat(hs, f01, F12_FRAMED);

            WireDecoder dec = new WireDecoder(EnumSet.allOf(Format.class));
            List<WireDecodeResult> observed = new ArrayList<>();
            boolean switched = false;
            for (int i = 0; i < stream.length; i++) {
                boolean eof = (i == stream.length - 1);
                PackTestSupport.GuardedBuffer gb = guarded(
                        new byte[] { stream[i] },
                        PackTestSupport.BufferKind.values()[i % PackTestSupport.BufferKind.values().length]);
                WireDecodeResult step = dec.feed(gb.buffer(), eof);
                gb.assertIntact(false);
                if (step instanceof WireDecodeResult.Handshake h) {
                    observed.add(h);
                    dec.switchTo(codec);
                    switched = true;
                } else if (!(step instanceof WireDecodeResult.NeedMore)) {
                    observed.add(step);
                }
            }
            assertTrue(switched);
            assertEquals(WireDecodeResult.End.INSTANCE, dec.feed(ByteBuffer.wrap(new byte[0]), true));
            assertEquals(3, observed.size());
            assertEquals(new WireDecodeResult.Handshake(HubProtocol.MESSAGEPACK, version), observed.get(0));
            assertEquals(new WireDecodeResult.Message(expectedReferenceMessage("F01")), observed.get(1));
            assertEquals(new WireDecodeResult.Message(WireMessage.Ping.INSTANCE), observed.get(2));
        }

        // 2. Every binary F01..F16 split at every 2-part cut and disconnected mid-frame -> TRUNCATED.
        List<byte[]> binaryFixtures = new ArrayList<>();
        for (Object item : asList(root.get("cases"))) {
            Map<String, Object> c = asMap(item);
            if (!"messagepack".equals(c.get("variant"))) {
                continue;
            }
            String caseId = (String) c.get("caseId");
            byte[] framed = fromHex((String) c.get("framedHex"));
            binaryFixtures.add(framed);
            WireMessage expected = expectedReferenceMessage(caseId);

            for (int cut = 1; cut < framed.length; cut++) {
                // Two-part split delivers exact message and clean End.
                WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                PackTestSupport.GuardedBuffer p1 = guarded(Arrays.copyOfRange(framed, 0, cut), PackTestSupport.BufferKind.DIRECT);
                PackTestSupport.GuardedBuffer p2 = guarded(Arrays.copyOfRange(framed, cut, framed.length), PackTestSupport.BufferKind.NONZERO_SLICE);
                assertEquals(WireDecodeResult.NeedMore.INSTANCE, dec.feed(p1.buffer(), false));
                p1.assertIntact(false);
                WireDecodeResult.Message msg = assertInstanceOf(WireDecodeResult.Message.class, dec.feed(p2.buffer(), true));
                p2.assertIntact(false);
                assertEquals(expected, msg.message(), caseId + " cut=" + cut);
                if (!(expected instanceof WireMessage.Close)) {
                    assertEquals(WireDecodeResult.End.INSTANCE, dec.feed(p2.buffer(), true));
                }

                // Disconnecting at cut -> TRUNCATED.
                WireDecoder truncDec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                WireDecodeResult.Failure trunc = assertInstanceOf(
                        WireDecodeResult.Failure.class,
                        truncDec.feed(ByteBuffer.wrap(framed, 0, cut), true),
                        caseId + " disconnect cut=" + cut);
                assertEquals(WireErrorCode.TRUNCATED, trunc.code());

                // Recoverable detach discards stale partial prefix and accepts a fresh complete frame cleanly.
                WireDecoder detachDec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                assertEquals(WireDecodeResult.NeedMore.INSTANCE,
                        detachDec.feed(ByteBuffer.wrap(framed, 0, cut), false));
                detachDec.discardPartialOnDetach();
                WireDecodeResult.Message afterDetach = assertInstanceOf(
                        WireDecodeResult.Message.class,
                        detachDec.feed(ByteBuffer.wrap(F12_FRAMED), true));
                assertEquals(WireMessage.Ping.INSTANCE, afterDetach.message());
                assertEquals(WireDecodeResult.End.INSTANCE, detachDec.feed(ByteBuffer.wrap(new byte[0]), true));
            }
        }
        assertEquals(16, binaryFixtures.size());

        // 3. Exact inbound (32,767 / 32,768 / 32,769) and outbound (65,535 / 65,536 / 65,537) framed limits (SR-P11).
        verifyInboundFramedSize(32_767, true);
        verifyInboundFramedSize(32_768, true);
        verifyInboundFramedSize(32_769, false);

        verifyOutboundFramedSize(65_535, true);
        verifyOutboundFramedSize(65_536, true);
        verifyOutboundFramedSize(65_537, false);

        // 4. Exercise the manifest seed and retain coverage of the original mutation sequence.
        String manifest = Files.readString(PackTestSupport.vectorsDir().resolve("manifest.json"));
        long seed = ((Number) asMap(PackTestSupport.parseVectorJson(manifest)).get("seed")).longValue();
        verifyMutations(binaryFixtures, seed);
        verifyMutations(binaryFixtures, 0x5352_5041_434BL);
    }

    /**
     * Mutates official frames and drains each random split through EOF or a terminal result.
     *
     * @param binaryFixtures original bytes in manifest order, left unchanged
     * @param seed reproducible sequence of mutations and fragment sizes
     */
    private void verifyMutations(List<byte[]> binaryFixtures, long seed) {
        Random rng = new Random(seed);
        for (int trial = 0; trial < 250; trial++) {
            byte[] base = binaryFixtures.get(trial % binaryFixtures.size()).clone();
            int mode = rng.nextInt(5);
            byte[] mutated = switch (mode) {
                case 0 -> {
                    int pos = rng.nextInt(base.length);
                    base[pos] ^= (byte) (1 + rng.nextInt(255));
                    yield base;
                }
                case 1 -> concat(base, new byte[] { (byte) rng.nextInt(256) });
                case 2 -> Arrays.copyOf(base, Math.max(1, rng.nextInt(base.length)));
                case 3 -> {
                    byte[] randBody = new byte[1 + rng.nextInt(32)];
                    rng.nextBytes(randBody);
                    yield frameBinary(randBody);
                }
                default -> concat(base, F12_FRAMED);
            };
            WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            int offset = 0;
            int steps = 0;
            boolean terminated = false;
            while (!terminated && steps < 512) {
                int chunkLen = Math.min(mutated.length - offset, 1 + rng.nextInt(5));
                boolean eof = (offset + chunkLen >= mutated.length);
                ByteBuffer chunk = ByteBuffer.wrap(mutated, offset, chunkLen);
                offset += chunkLen;
                while (true) {
                    steps++;
                    assertTrue(steps < 512, "Fuzz decoder must make bounded progress on trial " + trial);
                    WireDecodeResult res = dec.feed(chunk, eof);
                    if (res instanceof WireDecodeResult.NeedMore) {
                        assertFalse(eof, "NeedMore at EOF for seed " + seed + " trial " + trial);
                        assertEquals(0, chunk.remaining());
                        break;
                    }
                    if (res instanceof WireDecodeResult.End || res instanceof WireDecodeResult.Failure) {
                        terminated = true;
                        break;
                    }
                    if (res instanceof WireDecodeResult.Message m && m.message() instanceof WireMessage.Close) {
                        terminated = true;
                        break;
                    }
                }
            }
            assertTrue(terminated, "Fuzz trial " + trial + " must terminate at EOF");
        }
    }

    /**
     * Exercises SR-P11 independently framed ASCII and multibyte Echo calls at both sides of the size limit.
     * The third prefix in a batch must fail without consuming its body or losing the first two results.
     */
    @Test
    void echoFrameLimitsAndBatch() {
        int cap = WireDecoder.DEFAULT_MAX_INBOUND_BYTES;
        for (String tail : List.of("a", "🌏")) {
            byte[][] frames = new byte[3][];
            WireDecodeResult.Message[] expected = new WireDecodeResult.Message[2];
            for (int i = 0; i < frames.length; i++) {
                int size = cap - 1 + i;
                // The three-byte prefix and [1, {}, nil, "Echo", [str16], []] cost 17 bytes in total.
                int length = size - 17;
                String text = "a".repeat(length - tail.getBytes(StandardCharsets.UTF_8).length) + tail;
                frames[i] = frameBinary(concat(fromHex("960180c0a44563686f91da"),
                        new byte[] { (byte) (length >>> 8), (byte) length },
                        text.getBytes(StandardCharsets.UTF_8), fromHex("90")));
                assertEquals(size, frames[i].length);
                WireDecoder decoder = WireDecoder.active(codec, cap);
                ByteBuffer whole = ByteBuffer.wrap(frames[i]);
                if (size > cap) {
                    assertEquals(WireErrorCode.FRAME_TOO_LARGE,
                            assertInstanceOf(WireDecodeResult.Failure.class, decoder.feed(whole, true)).code());
                    assertEquals(3, whole.position());
                    continue;
                }
                expected[i] = new WireDecodeResult.Message(new WireMessage.Invocation(
                        Map.of(), Optional.empty(), "Echo", List.of(WireValue.of(new HubValue.Text(text))), List.of()));
                assertEquals(expected[i], decoder.feed(whole, true));
                assertEquals(WireDecodeResult.End.INSTANCE, decoder.feed(whole, true));
                for (int cut : new int[] { 2, 3, size - 2, size - 1 }) {
                    WireDecoder split = WireDecoder.active(codec, cap);
                    assertEquals(WireDecodeResult.NeedMore.INSTANCE, split.feed(ByteBuffer.wrap(frames[i], 0, cut), false));
                    assertEquals(expected[i], split.feed(ByteBuffer.wrap(frames[i], cut, size - cut), true));
                }
            }

            WireDecoder decoder = WireDecoder.active(codec, cap);
            ByteBuffer batch = ByteBuffer.wrap(concat(frames));
            assertEquals(expected[0], decoder.feed(batch, true));
            assertEquals(expected[1], decoder.feed(batch, true));
            assertEquals(WireErrorCode.FRAME_TOO_LARGE,
                    assertInstanceOf(WireDecodeResult.Failure.class, decoder.feed(batch, true)).code());
            assertEquals(frames[2].length - 3, batch.remaining());
        }
    }

    /**
     * SR-C02: runs {@link PackTwoJvmProbeMain} in two fresh JDK 27 child processes — one with default JVM options and
     * one with {@code --sun-misc-unsafe-memory-access=deny -Dmsgpack.universal-buffer=true} — asserting identical
     * stdout digests (outputs and rejection categories) and verifying that {@link MessagePackBodyCodec} never mutates
     * the process-wide {@code msgpack.universal-buffer} system property.
     *
     * @param directory JUnit-managed directory for separate child output streams
     * @throws IOException if a child JVM process cannot be launched
     * @throws InterruptedException if waiting for a child JVM process is interrupted
     */
    @Test
    void twoJvmUniversalBufferParityAndNoSystemPropertyMutation(@TempDir Path directory)
            throws IOException, InterruptedException {
        // Verify local JVM does not have msgpack.universal-buffer mutated by running codec operations.
        String propBefore = System.getProperty("msgpack.universal-buffer");
        assertInstanceOf(BodyReadResult.Decoded.class, codec.read(ByteBuffer.wrap(fromHex("9106"))));
        assertEquals(propBefore, System.getProperty("msgpack.universal-buffer"),
                "MessagePackBodyCodec must never mutate process-wide msgpack.universal-buffer");

        ChildRun defaultRun = runTwoJvmChild(directory, List.of());
        ChildRun universalRun = runTwoJvmChild(directory, List.of(
                "--sun-misc-unsafe-memory-access=deny",
                "-Dmsgpack.universal-buffer=true"));

        assertEquals(0, defaultRun.exitCode, "Default JVM child failed: " + defaultRun.stderr);
        assertEquals(0, universalRun.exitCode, "Universal-buffer JVM child failed: " + universalRun.stderr);
        assertEquals(defaultRun.stdout, universalRun.stdout,
                "Default and universal-buffer JDK 27 JVMs must produce byte-identical outputs and rejections");
        assertTrue(defaultRun.stdout.contains("PROP_MUTATED=false"), "Default JVM must not mutate property");
        assertTrue(universalRun.stdout.contains("PROP_MUTATED=false"), "Universal JVM must not mutate property");
        assertTrue(defaultRun.stdout.contains("CASES=16"), "Probe must verify all 16 F01..F16 encodings");
        assertTrue(universalRun.stderr.isBlank(),
                "Universal-buffer JDK 27 JVM with --sun-misc-unsafe-memory-access=deny should produce clean stderr, got: "
                        + universalRun.stderr);
        assertEquals(
                sha256Hex(defaultRun.stdout.getBytes(StandardCharsets.UTF_8)),
                sha256Hex(universalRun.stdout.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * SR-P12 negative controls: corrupts valid F01..F16 bodies (byte flip, appended byte, truncation, void-vs-null
     * swap) and proves independent codec and digest assertions reject every corruption.
     */
    @Test
    void negativeControlsCatchCorruption() {
        byte[] f01Unframed = fromHex("960180a169a44563686f91a16190");
        String f01Sha = sha256Hex(f01Unframed);

        // 1. Flipping a payload byte changes digest and decoded value.
        byte[] flipped = f01Unframed.clone();
        flipped[flipped.length - 2] ^= 0x01;
        assertNotEquals(f01Sha, sha256Hex(flipped));
        BodyReadResult.Decoded flippedDec = assertInstanceOf(
                BodyReadResult.Decoded.class, codec.read(ByteBuffer.wrap(flipped)));
        assertNotEquals(expectedReferenceMessage("F01"), flippedDec.message());

        // 2. Appending a trailing byte fails MALFORMED_FRAME.
        byte[] appended = concat(f01Unframed, new byte[] { 0x00 });
        assertEquals(WireErrorCode.MALFORMED_FRAME,
                assertInstanceOf(BodyReadResult.Failure.class, codec.read(ByteBuffer.wrap(appended))).code());

        // 3. Truncating the last byte fails MALFORMED_FRAME.
        byte[] truncated = Arrays.copyOf(f01Unframed, f01Unframed.length - 1);
        assertEquals(WireErrorCode.MALFORMED_FRAME,
                assertInstanceOf(BodyReadResult.Failure.class, codec.read(ByteBuffer.wrap(truncated))).code());

        // 4. Swapping F07 (void) and F09 (null result) produces unequal outcomes.
        BodyReadResult.Decoded f07 = assertInstanceOf(
                BodyReadResult.Decoded.class, codec.read(ByteBuffer.wrap(fromHex("940380a16902"))));
        BodyReadResult.Decoded f09 = assertInstanceOf(
                BodyReadResult.Decoded.class, codec.read(ByteBuffer.wrap(fromHex("950380a16903c0"))));
        assertNotEquals(f07.message(), f09.message());
    }

    /**
     * Builds a valid {@link WireMessage.StreamItem} whose framed binary representation has exact byte length
     * {@code targetFramedLength} and checks acceptance or {@link WireErrorCode#FRAME_TOO_LARGE} on inbound decode.
     *
     * @param targetFramedLength desired total framed length in bytes (must be at least 12)
     * @param shouldAccept {@code true} if within default 32,768-byte cap
     */
    private void verifyInboundFramedSize(int targetFramedLength, boolean shouldAccept) {
        WireMessage.StreamItem msg = buildStreamItemOfExactFramedSize(targetFramedLength);
        byte[] framed = encodeBypassingCap(msg);
        assertEquals(targetFramedLength, framed.length, "Constructed frame length mismatch");

        WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        WireDecodeResult res = dec.feed(ByteBuffer.wrap(framed), true);
        if (shouldAccept) {
            WireDecodeResult.Message decoded = assertInstanceOf(WireDecodeResult.Message.class, res);
            assertEquals(msg, decoded.message());
        } else {
            WireDecodeResult.Failure fail = assertInstanceOf(WireDecodeResult.Failure.class, res);
            assertEquals(WireErrorCode.FRAME_TOO_LARGE, fail.code());
        }
    }

    /**
     * Builds a valid {@link WireMessage.StreamItem} whose framed binary representation has exact byte length
     * {@code targetFramedLength} and checks acceptance or {@link WireErrorCode#FRAME_TOO_LARGE} on outbound
     * {@link WireEncoder#encode}.
     *
     * @param targetFramedLength desired total framed length in bytes
     * @param shouldAccept {@code true} if within fixed 65,536-byte outbound cap
     */
    private void verifyOutboundFramedSize(int targetFramedLength, boolean shouldAccept) {
        WireMessage.StreamItem msg = buildStreamItemOfExactFramedSize(targetFramedLength);
        WireEncodeResult res = WireEncoder.encode(codec, msg);
        if (shouldAccept) {
            WireEncodeResult.Encoded enc = assertInstanceOf(WireEncodeResult.Encoded.class, res);
            assertEquals(targetFramedLength, enc.payload().length());
        } else {
            WireEncodeResult.Failure fail = assertInstanceOf(WireEncodeResult.Failure.class, res);
            assertEquals(WireErrorCode.FRAME_TOO_LARGE, fail.code());
        }
    }

    /**
     * Constructs a {@link WireMessage.StreamItem} carrying an ASCII string whose framed MessagePack encoding has exact
     * byte length {@code targetFramedLength} (for sizes in the 16,384..100,000 range where varint prefix is 3 bytes
     * and {@code STR16} header is 3 bytes, plus 5 bytes envelope header = 11 bytes overhead).
     *
     * @param targetFramedLength desired total framed byte length
     * @return stream item message matching that framed length
     */
    private static WireMessage.StreamItem buildStreamItemOfExactFramedSize(int targetFramedLength) {
        // Unframed body = 5 bytes (94 02 80 a1 69) + 3 bytes (STR16 header: da HI LO) + payloadLen.
        // Framed length = 3 bytes (varint for 16384..2097151) + unframedLen = 11 + payloadLen.
        int payloadLen = targetFramedLength - 11;
        char[] chars = new char[payloadLen];
        Arrays.fill(chars, 'x');
        return new WireMessage.StreamItem(Map.of(), "i", WireValue.of(new HubValue.Text(new String(chars))));
    }

    /**
     * Encodes a message directly via {@link MessagePackBodyCodec#write} with a generous cap and prepends binary varint
     * framing so inbound over-limit probes can be constructed cleanly.
     *
     * @param msg wire message to encode
     * @return framed binary bytes
     */
    private byte[] encodeBypassingCap(WireMessage msg) {
        io.github.izuloom.korda.signalr.internal.wire.frame.BodyWriteResult.Encoded body = assertInstanceOf(
                io.github.izuloom.korda.signalr.internal.wire.frame.BodyWriteResult.Encoded.class,
                codec.write(msg, 1_000_000));
        return frameBinary(body.unframedBytes());
    }

    /**
     * Captured output of a child JDK 27 process execution.
     *
     * @param exitCode process exit code
     * @param stdout captured UTF-8 standard output
     * @param stderr captured UTF-8 standard error
     */
    private record ChildRun(int exitCode, String stdout, String stderr) {}

    /**
     * Spawns a fresh JDK 27 child process executing {@link PackTwoJvmProbeMain} with the supplied JVM options.
     *
     * @param directory isolated capture directory reused after each process exits
     * @param jvmOptions extra JVM options before {@code -cp}
     * @return captured exit code, stdout, and stderr
     * @throws IOException if starting or reading the child process fails
     * @throws InterruptedException if waiting for exit is interrupted
     */
    private static ChildRun runTwoJvmChild(Path directory, List<String> jvmOptions) throws IOException, InterruptedException {
        Path javaBin = Path.of(System.getProperty("java.home"), "bin", "java");
        String classpath = System.getProperty("java.class.path");
        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin.toString());
        cmd.addAll(jvmOptions);
        cmd.add("-cp");
        cmd.add(classpath);
        cmd.add(PackTwoJvmProbeMain.class.getName());

        Path stdout = directory.resolve("stdout");
        Path stderr = directory.resolve("stderr");
        Process proc = new ProcessBuilder(cmd)
                .redirectOutput(stdout.toFile())
                .redirectError(stderr.toFile())
                .start();
        try (proc) {
            try {
                if (!proc.waitFor(30, TimeUnit.SECONDS)) {
                    throw new AssertionError("Child JDK 27 probe timed out");
                }
                return new ChildRun(proc.exitValue(), Files.readString(stdout), Files.readString(stderr));
            } finally {
                if (proc.isAlive()) {
                    proc.destroyForcibly().waitFor();
                }
            }
        }
    }
}
