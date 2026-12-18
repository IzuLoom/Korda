package io.github.izuloom.korda.device.jdk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.device.Ack;
import io.github.izuloom.korda.device.Capability;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.TransferOffer;
import io.github.izuloom.korda.device.jdk.internal.EnvelopeCodec;
import io.github.izuloom.korda.device.jdk.internal.JdkListener;
import java.io.IOException;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Verifies all 10 DEV-C01 SHA-256 wire vectors (5 transcript + extended Registered + 4 control),
 * DEV-P01/DEV-P02 parser boundaries, and DEV-D11 incremental UTF-8 / split-surrogate / Ping
 * interleaving in {@link EnvelopeCodec} and {@link JdkListener}.
 */
final class DevClientWireAndListenerTest {

    /** Verifies exact byte counts and SHA-256 digests for all 6 transcript and 4 control vectors. */
    @Test
    void matchesAllTenCanonicalWireVectors() throws IOException {
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Capability echo = new Capability(
                "demo", "echo", 1, "demo.read", 4, false, false, "demo.input", "demo.output");
        Manifest manifest = new Manifest(ep, List.of(echo), 1L);

        byte[] regBytes = EnvelopeCodec.encodeRegister(manifest, 65_536, List.of());
        assertEquals(344, regBytes.length);
        assertEquals("8b2c6fbbaeaf2189b6f29954b8871c6b9a9f6b86a0de6a094551c128093e22e2", EnvelopeCodec.sha256Hex(regBytes));

        byte[] regdMin = EnvelopeCodec.encodeRegistered(new EnvelopeCodec.RegisteredFrame(
                1, "c7", 7L, 65_536, 10_000L, 30_000L, 1L, Optional.empty(), Optional.empty()));
        assertEquals(129, regdMin.length);
        assertEquals("556efa7ab737b8e5297357e4ceca69d1ff868ff9b534eefeaa32730ed9706341", EnvelopeCodec.sha256Hex(regdMin));

        byte[] regdExt = EnvelopeCodec.encodeRegistered(new EnvelopeCodec.RegisteredFrame(
                1, "c7", 7L, 65_536, 10_000L, 30_000L, 1L, Optional.of("n1"), Optional.of(1_800_000_030_000L)));
        assertEquals(179, regdExt.length);
        assertEquals("7355c11b64106625dc45bd8fb50b09a3119cd479a61a67e4a160ba16ec477e1a", EnvelopeCodec.sha256Hex(regdExt));

        byte[] inv = EnvelopeCodec.encodeInvoke(new EnvelopeCodec.InvokeFrame(
                1, "c7", 7L, "down", "r9", ep, "demo", "echo", 1, 1_800_000_010_000L,
                "k9", "t9", "g9", "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8)));
        assertEquals(324, inv.length);
        assertEquals("b59a4105976699501e9cbdde76921c32cd69f0db40b5456bc7b24fbae40bd4d8", EnvelopeCodec.sha256Hex(inv));

        byte[] acc = EnvelopeCodec.encodeAccepted(new EnvelopeCodec.AcceptedFrame(
                1, "c7", 7L, "down", "r9", "RESERVED"));
        assertEquals(112, acc.length);
        assertEquals("76a6b1dd5c88e8b43a3adb1639d06533521289ca5dd2c5f2cab27832d80408d3", EnvelopeCodec.sha256Hex(acc));

        byte[] res = EnvelopeCodec.encodeResult(new EnvelopeCodec.ResultFrame(
                1, "c7", 7L, "down", "r9", "{\"echo\":\"ok\"}".getBytes(StandardCharsets.UTF_8)));
        assertEquals(122, res.length);
        assertEquals("6c6095b2cc48888bce6f6ae2ad9629b73e1f5a888c8661f67315e146eda03d61", EnvelopeCodec.sha256Hex(res));

        byte[] resume = EnvelopeCodec.encodeResume(new EnvelopeCodec.ResumeFrame(
                1, "c7", 7L, List.of(new Ack("a", 1L), new Ack("z", 0L)), 1L));
        assertEquals(144, resume.length);
        assertEquals("7f327bece12f0747dcdffdd17ec5814f6171d97c6629406961285427ec801146", EnvelopeCodec.sha256Hex(resume));

        byte[] snap = EnvelopeCodec.encodeSnapshot(new EnvelopeCodec.SnapshotFrame(
                1, "c7", 7L, 1L, List.of(new Ack("a", 2L), new Ack("z", 0L)), false));
        assertEquals(170, snap.length);
        assertEquals("c8ddead3f22aeb7eacbea7180e93b7d41c0b1b1f40c6937a0d9662922b49875c", EnvelopeCodec.sha256Hex(snap));

        TransferOffer offer = new TransferOffer(
                "tr01", "f1", TransferOffer.Direction.UPLOAD, 3L,
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                1_800_000_010_000L, "gt");
        byte[] offerBytes = EnvelopeCodec.encodeTransferOffer(new EnvelopeCodec.TransferOfferFrame(
                1, "c7", 7L, "up", offer));
        assertEquals(277, offerBytes.length);
        assertEquals("fc3349a00cc52f616d773eb03fb82507f667bc6d5110542fbb0c24e03b92bf8f", EnvelopeCodec.sha256Hex(offerBytes));

        byte[] readyBytes = EnvelopeCodec.encodeTransferReady(new EnvelopeCodec.TransferReadyFrame(
                1, "c7", 7L, "up", offer, 4_194_304L));
        assertEquals(299, readyBytes.length);
        assertEquals("8d9e798b8cf896abbcf27e31cab10557e5adcee70e05f0ad1949fbf0040a60b6", EnvelopeCodec.sha256Hex(readyBytes));

        // Round-trip decode every vector.
        for (byte[] vector : List.of(regBytes, regdMin, regdExt, inv, acc, res, resume, snap, offerBytes, readyBytes)) {
            EnvelopeCodec.WireFrame decoded = EnvelopeCodec.decode(vector, 65_536);
            assertTrue(decoded != null && !decoded.kind().isEmpty());
        }
    }

    /** Covers DEV-P02 malformed frames, 65536/65537 whitespace boundary, unknown optional vs required, and Jackson gaps. */
    @Test
    void devP02StrictParserBoundaries() {
        String base = "{\"v\":1,\"kind\":\"Accepted\",\"connectionId\":\"c7\",\"epoch\":\"7\","
                + "\"direction\":\"down\",\"requestId\":\"r9\",\"stage\":\"RESERVED\"}";
        int padLen = 65_536 - base.length();
        byte[] exact65536 = (base + " ".repeat(padLen)).getBytes(StandardCharsets.UTF_8);
        assertEquals(65_536, exact65536.length);
        assertEquals("Accepted", EnvelopeCodec.decode(exact65536, 65_536).kind());

        byte[] over65537 = (base + " ".repeat(padLen + 1)).getBytes(StandardCharsets.UTF_8);
        assertEquals(65_537, over65537.length);
        assertThrows(IllegalArgumentException.class, () -> EnvelopeCodec.decode(over65537, 65_536));

        // Unknown optional extension within limits leaves parsed values unchanged.
        String withOptional = base.substring(0, base.length() - 1) + ",\"extOpt\":\"ignored\"}";
        assertEquals("Accepted", EnvelopeCodec.decode(withOptional.getBytes(StandardCharsets.UTF_8), 65_536).kind());

        // Unknown required option fails closed.
        String withRequired = base.substring(0, base.length() - 1) + ",\"required\":[\"futureOpt\"]}";
        assertThrows(IllegalArgumentException.class,
                () -> EnvelopeCodec.decode(withRequired.getBytes(StandardCharsets.UTF_8), 65_536));

        // Escaped duplicate key fails.
        String dupKey = "{\"v\":1,\"kind\":\"Accepted\",\"\\u006bind\":\"Accepted\",\"connectionId\":\"c7\","
                + "\"epoch\":\"7\",\"direction\":\"down\",\"requestId\":\"r9\",\"stage\":\"RESERVED\"}";
        assertThrows(IllegalArgumentException.class,
                () -> EnvelopeCodec.decode(dupKey.getBytes(StandardCharsets.UTF_8), 65_536));

        // Explicit JSON null fails even in unknown optional field.
        String withNull = base.substring(0, base.length() - 1) + ",\"ext\":null}";
        assertThrows(IllegalArgumentException.class,
                () -> EnvelopeCodec.decode(withNull.getBytes(StandardCharsets.UTF_8), 65_536));

        // Trailing second root object fails.
        String trailing = base + "{}";
        assertThrows(IllegalArgumentException.class,
                () -> EnvelopeCodec.decode(trailing.getBytes(StandardCharsets.UTF_8), 65_536));

        // Escaped lone high surrogate fails.
        String loneSurrogate = base.substring(0, base.length() - 1) + ",\"ext\":\"\\ud83d\"}";
        assertThrows(IllegalArgumentException.class,
                () -> EnvelopeCodec.decode(loneSurrogate.getBytes(StandardCharsets.UTF_8), 65_536));

        // Depth 17 fails.
        String deep = base.substring(0, base.length() - 1)
                + ",\"ext\":" + "[".repeat(16) + "1" + "]".repeat(16) + "}";
        assertThrows(IllegalArgumentException.class,
                () -> EnvelopeCodec.decode(deep.getBytes(StandardCharsets.UTF_8), 65_536));

        // 4097 tokens fails.
        StringBuilder manyTokens = new StringBuilder(base.substring(0, base.length() - 1));
        manyTokens.append(",\"ext\":[");
        for (int i = 0; i < 4_100; i++) {
            if (i > 0) {
                manyTokens.append(',');
            }
            manyTokens.append('1');
        }
        manyTokens.append("]}");
        assertThrows(IllegalArgumentException.class,
                () -> EnvelopeCodec.decode(manyTokens.toString().getBytes(StandardCharsets.UTF_8), 65_536));

        // Non-canonical base64url low-bit mutation fails.
        String badB64 = "{\"v\":1,\"kind\":\"Result\",\"connectionId\":\"c7\",\"epoch\":\"7\","
                + "\"direction\":\"down\",\"requestId\":\"r9\",\"payload\":\"eyJlY2hvIjoib2sifR\"}";
        assertThrows(IllegalArgumentException.class,
                () -> EnvelopeCodec.decode(badB64.getBytes(StandardCharsets.UTF_8), 65_536));

        // Leading zero decimal long fails.
        String leadZero = "{\"v\":1,\"kind\":\"Accepted\",\"connectionId\":\"c7\",\"epoch\":\"07\","
                + "\"direction\":\"down\",\"requestId\":\"r9\",\"stage\":\"RESERVED\"}";
        assertThrows(IllegalArgumentException.class,
                () -> EnvelopeCodec.decode(leadZero.getBytes(StandardCharsets.UTF_8), 65_536));

        // Partial ownerNode without ownerExpiresMs fails.
        String partialOwner = "{\"v\":1,\"kind\":\"Registered\",\"connectionId\":\"c7\",\"epoch\":\"7\","
                + "\"maxBytes\":65536,\"heartbeatMs\":\"10000\",\"ttlMs\":\"30000\",\"revision\":\"1\",\"ownerNode\":\"n1\"}";
        assertThrows(IllegalArgumentException.class,
                () -> EnvelopeCodec.decode(partialOwner.getBytes(StandardCharsets.UTF_8), 65_536));

        // UTF-8 BOM fails.
        byte[] bom = new byte[base.length() + 3];
        bom[0] = (byte) 0xEF;
        bom[1] = (byte) 0xBB;
        bom[2] = (byte) 0xBF;
        System.arraycopy(base.getBytes(StandardCharsets.UTF_8), 0, bom, 3, base.length());
        assertThrows(IllegalArgumentException.class, () -> EnvelopeCodec.decode(bom, 65_536));
    }

    /** Covers DEV-D11 split surrogate across fragments with intervening Ping and demand replenishment. */
    @Test
    void devD11SplitSurrogateSurvivesInterveningPingAndRejectsBadText() {
        List<byte[]> received = new ArrayList<>();
        List<byte[]> pings = new ArrayList<>();
        AtomicInteger violations = new AtomicInteger();
        AtomicInteger requests = new AtomicInteger();

        JdkListener listener = new JdkListener(8_192, new JdkListener.FrameSink() {
            /** Records open. */
            @Override
            public void onOpen(WebSocket webSocket) {}

            /** Records assembled text bytes. */
            @Override
            public void onCompleteText(byte[] utf8Bytes) {
                received.add(utf8Bytes);
            }

            /** Records Ping/Pong control frames. */
            @Override
            public void onControlFrame(boolean pong, byte[] payload) {
                if (!pong) {
                    pings.add(payload);
                }
            }

            /** Records frame violation count. */
            @Override
            public void onFrameViolation(int closeCode, String reason) {
                violations.incrementAndGet();
            }

            /** Ignores terminal callback. */
            @Override
            public void onTerminated(int statusCode, Throwable error) {}
        });

        WebSocket stubWs = new StubWebSocket(requests);
        listener.onOpen(stubWs);
        // {"x":"😀"} -> 10 UTF-16 code units, 12 UTF-8 bytes; split right between high and low surrogate!
        String full = "{\"x\":\"\uD83D\uDE00\"}";
        assertEquals(10, full.length());
        assertEquals(12, full.getBytes(StandardCharsets.UTF_8).length);
        listener.onText(stubWs, full.substring(0, 7), false); // ends with high surrogate \uD83D
        listener.onPing(stubWs, ByteBuffer.wrap(new byte[] {'Z'}));
        listener.onText(stubWs, full.substring(7), true); // starts with low surrogate \uDE00

        assertEquals(1, received.size());
        assertArrayEquals(full.getBytes(StandardCharsets.UTF_8), received.get(0));
        assertEquals(1, pings.size());
        assertArrayEquals(new byte[] {'Z'}, pings.get(0));
        assertEquals(0, violations.get());
        assertEquals(4, requests.get()); // onOpen + 2 onText + 1 onPing

        // As a Wire v1 frame, {"x":"😀"} fails missing envelope fields.
        assertThrows(IllegalArgumentException.class, () -> EnvelopeCodec.decode(received.get(0), 8_192));

        // Dangling high surrogate at last=true triggers CLOSE_BAD_TEXT (4007).
        AtomicReference<Integer> badCode = new AtomicReference<>();
        JdkListener badListener = new JdkListener(8_192, new JdkListener.FrameSink() {
            /** Ignores open. */
            @Override
            public void onOpen(WebSocket webSocket) {}

            /** Ignores text. */
            @Override
            public void onCompleteText(byte[] utf8Bytes) {}

            /** Ignores control. */
            @Override
            public void onControlFrame(boolean pong, byte[] payload) {}

            /** Captures violation code. */
            @Override
            public void onFrameViolation(int closeCode, String reason) {
                badCode.set(closeCode);
            }

            /** Ignores termination. */
            @Override
            public void onTerminated(int statusCode, Throwable error) {}
        });
        badListener.onText(stubWs, "{\"x\":\"\uD83D", true);
        assertEquals(JdkListener.CLOSE_BAD_TEXT, badCode.get());
    }

    /** Minimal WebSocket stub counting request(1) demand calls. */
    private static final class StubWebSocket implements WebSocket {
        private final AtomicInteger requests;

        /** Creates a WebSocket stub recording request increments. */
        StubWebSocket(AtomicInteger requests) {
            this.requests = requests;
        }

        /** Returns completed text send. */
        @Override
        public CompletableFuture<WebSocket> sendText(CharSequence data, boolean last) {
            return CompletableFuture.completedFuture(this);
        }

        /** Returns completed binary send. */
        @Override
        public CompletableFuture<WebSocket> sendBinary(ByteBuffer data, boolean last) {
            return CompletableFuture.completedFuture(this);
        }

        /** Returns completed ping send. */
        @Override
        public CompletableFuture<WebSocket> sendPing(ByteBuffer message) {
            return CompletableFuture.completedFuture(this);
        }

        /** Returns completed pong send. */
        @Override
        public CompletableFuture<WebSocket> sendPong(ByteBuffer message) {
            return CompletableFuture.completedFuture(this);
        }

        /** Returns completed close send. */
        @Override
        public CompletableFuture<WebSocket> sendClose(int statusCode, String reason) {
            return CompletableFuture.completedFuture(this);
        }

        /** Counts callback credit replenishments. */
        @Override
        public void request(long n) {
            requests.addAndGet((int) n);
        }

        /** Returns empty subprotocol. */
        @Override
        public String getSubprotocol() {
            return "";
        }

        /** Reports output open. */
        @Override
        public boolean isOutputClosed() {
            return false;
        }

        /** Reports input open. */
        @Override
        public boolean isInputClosed() {
            return false;
        }

        /** No-op abort. */
        @Override
        public void abort() {}
    }
}
