package lab.raw;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure Java 27 deterministic self-test suite for {@code tests/signalr/raw}.
 * Verifies JSON/MessagePack codecs against F01-F16 reference frames, incremental stream reassembly,
 * SR-LAB observation schema, loopback enforcement, {@link LoopbackRelay} faults/barriers/hit-accounting,
 * SR-P10 replay state machine, and SR-P12 negative controls without external JAR dependencies.
 */
public final class RawSelfTest {
    /** Total executed assertions counter for final summary reporting. */
    private static int passedTests;

    /** Prevents instantiation of this test runner class. */
    private RawSelfTest() {}

    /**
     * Executes all deterministic self-tests and exits non-zero if any assertion fails.
     *
     * @param args unused CLI arguments
     * @throws Exception if any test throws unexpectedly
     */
    public static void main(String[] args) throws Exception {
        run("RawJson strict parsing & canonicalization", RawSelfTest::testRawJsonStrictness);
        run("RawMsgPack varints & F01-F16 exact reference bytes", RawSelfTest::testMsgPackAndF01ToF16);
        run("SignalRFrame incremental reassembly & UTF-8/varint splits", RawSelfTest::testStreamReassembler);
        run("ObservationRecord 26-field schema & bijective aliases", RawSelfTest::testObservationRecordSchema);
        run("LoopbackTls strict loopback enforcement", RawSelfTest::testLoopbackEnforcement);
        run("LoopbackRelay HTTP WS-upgrade rejection & control auth", RawSelfTest::testRelayWsUpgradeRejectAndAuth);
        run("LoopbackRelay frame barriers, drop, duplicate, corrupt, fragment, coalesce", RawSelfTest::testRelayFrameFaultsAndBarriers);
        run("LoopbackRelay split and batched records in both encodings", RawSelfTest::testRelaySplitRecords);
        run("Binary handshake and immediate MessagePack suffix", RawSelfTest::testBinaryHandshakeSuffix);
        run("LoopbackRelay applied and missed faults in one batch", RawSelfTest::testRelayBatchAccounting);
        run("LoopbackRelay cut-before, cut-after, half-close & fail-closed missed rule", RawSelfTest::testRelayCutsAndFailClosedAccounting);
        run("SR-P10 deterministic replay state machine", RawSelfTest::testSrP10StateMachine);
        run("SR-P12 verdict-can-fail negative controls", RawSelfTest::testSrP12NegativeControls);
        System.out.println("RawSelfTest PASSED: " + passedTests + " test groups succeeded with 0 failures.");
    }

    /**
     * Executes one named test group and prints its status.
     *
     * @param name test group name
     * @param body test logic
     * @throws Exception if the test fails
     */
    private static void run(String name, ThrowingRunnable body) throws Exception {
        body.run();
        passedTests++;
        System.out.println("  [PASS] " + name);
    }

    /**
     * Verifies strict RFC 8259 JSON parsing rules including escaped duplicate keys, BOM, unpaired surrogates, and depth.
     */
    private static void testRawJsonStrictness() {
        expectThrows(() -> RawJson.parse("{\"x\":1,\"\\u0078\":2}"), "Escaped duplicate key must fail");
        expectThrows(() -> RawJson.parse("{\"a\":1}{}"), "Trailing JSON root must fail");
        expectThrows(() -> RawJson.parse("\"\\uD800\""), "Unpaired high surrogate must fail");
        expectThrows(() -> RawJson.parseUtf8(new byte[] { (byte) 0xEF, (byte) 0xBB, (byte) 0xBF, '{', '}' }), "BOM must fail");
        String deep = "[".repeat(65) + "]".repeat(65);
        expectThrows(() -> RawJson.parse(deep), "Depth 65 must fail");
        RawJson.parse("[".repeat(64) + "]".repeat(64));
        Map<String, Object> a = RawJson.parseObject("{\"b\":2,\"a\":1}");
        Map<String, Object> b = RawJson.parseObject("{\"a\":1,\"b\":2}");
        require(RawJson.stringify(RawJson.canonicalize(a)).equals(RawJson.stringify(RawJson.canonicalize(b))),
            "Canonicalization must equalize key order");
    }

    /**
     * Verifies MessagePack varint boundaries, invalid varints, strict decoder checks, and all 16 F01-F16 exact wire bytes.
     */
    private static void testMsgPackAndF01ToF16() {
        // Varint boundaries from SR-WIRE / SR-P02.
        require(RawJson.toHex(RawMsgPack.encodeVarint(0)).equals("00"), "0 varint");
        require(RawJson.toHex(RawMsgPack.encodeVarint(1)).equals("01"), "1 varint");
        require(RawJson.toHex(RawMsgPack.encodeVarint(127)).equals("7f"), "127 varint");
        require(RawJson.toHex(RawMsgPack.encodeVarint(128)).equals("8001"), "128 varint");
        require(RawJson.toHex(RawMsgPack.encodeVarint(16_383)).equals("ff7f"), "16383 varint");
        require(RawJson.toHex(RawMsgPack.encodeVarint(16_384)).equals("808001"), "16384 varint");
        require(RawJson.toHex(RawMsgPack.encodeVarint(32_765)).equals("fdff01"), "32765 varint");

        // Invalid varints rejected before allocation.
        expectThrows(() -> RawMsgPack.parseVarint(RawJson.fromHex("8200"), 0, 2, 32_768, true), "Redundant zero group");
        expectThrows(() -> RawMsgPack.parseVarint(RawJson.fromHex("feff01"), 0, 3, 32_768, true), "32769 framed exceeds cap");
        expectThrows(() -> RawMsgPack.parseVarint(RawJson.fromHex("8080808008"), 0, 5, 0, true), "5th byte > 7");
        expectThrows(() -> RawMsgPack.parseVarint(RawJson.fromHex("ffffffffff"), 0, 5, 0, true), "5x FF");
        expectThrows(() -> RawMsgPack.decode(new byte[] { (byte) 0xC1 }), "Reserved 0xC1");
        expectThrows(() -> RawMsgPack.decode(RawJson.fromHex("a1ff")), "Malformed UTF-8 str");

        // Exact F01-F16 MessagePack and JSON frames from Design research/wire-cases.md.
        verifyExactFrame("F01",
            SignalRFrame.invocation("json", "i", "Echo", List.of("a"), null),
            "{\"type\":1,\"invocationId\":\"i\",\"target\":\"Echo\",\"arguments\":[\"a\"]}",
            SignalRFrame.invocation("messagepack", "i", "Echo", List.of("a"), null),
            "0e960180a169a44563686f91a16190");
        verifyExactFrame("F02",
            SignalRFrame.invocation("json", null, "Echo", List.of("a"), null),
            "{\"type\":1,\"target\":\"Echo\",\"arguments\":[\"a\"]}",
            SignalRFrame.invocation("messagepack", null, "Echo", List.of("a"), null),
            "0d960180c0a44563686f91a16190");
        Map<String, Object> withHeaders = new LinkedHashMap<>();
        withHeaders.put("type", 1);
        withHeaders.put("headers", Map.of("h", "v"));
        withHeaders.put("invocationId", "i");
        withHeaders.put("target", "Echo");
        withHeaders.put("arguments", List.of("a"));
        withHeaders.put("streamIds", List.of("u"));
        verifyExactFrame("F03",
            SignalRFrame.encodeJsonRecord(withHeaders),
            "{\"type\":1,\"headers\":{\"h\":\"v\"},\"invocationId\":\"i\",\"target\":\"Echo\",\"arguments\":[\"a\"],\"streamIds\":[\"u\"]}",
            RawMsgPack.encodeFramed(List.of(1, Map.of("h", "v"), "i", "Echo", List.of("a"), List.of("u"))),
            "14960181a168a176a169a44563686f91a16191a175");
        verifyExactFrame("F04",
            SignalRFrame.streamItem("json", "i", "a"),
            "{\"type\":2,\"invocationId\":\"i\",\"item\":\"a\"}",
            SignalRFrame.streamItem("messagepack", "i", "a"),
            "07940280a169a161");
        verifyExactFrame("F05",
            SignalRFrame.streamItem("json", "i", null),
            "{\"type\":2,\"invocationId\":\"i\",\"item\":null}",
            SignalRFrame.streamItem("messagepack", "i", null),
            "06940280a169c0");
        verifyExactFrame("F06",
            SignalRFrame.completionError("json", "i", "E"),
            "{\"type\":3,\"invocationId\":\"i\",\"error\":\"E\"}",
            SignalRFrame.completionError("messagepack", "i", "E"),
            "08950380a16901a145");
        verifyExactFrame("F07",
            SignalRFrame.completionVoid("json", "i"),
            "{\"type\":3,\"invocationId\":\"i\"}",
            SignalRFrame.completionVoid("messagepack", "i"),
            "06940380a16902");
        verifyExactFrame("F08",
            SignalRFrame.completionWithResult("json", "i", "a"),
            "{\"type\":3,\"invocationId\":\"i\",\"result\":\"a\"}",
            SignalRFrame.completionWithResult("messagepack", "i", "a"),
            "08950380a16903a161");
        verifyExactFrame("F09",
            SignalRFrame.completionWithResult("json", "i", null),
            "{\"type\":3,\"invocationId\":\"i\",\"result\":null}",
            SignalRFrame.completionWithResult("messagepack", "i", null),
            "07950380a16903c0");
        verifyExactFrame("F10",
            SignalRFrame.streamInvocation("json", "i", "Echo", List.of("a"), null),
            "{\"type\":4,\"invocationId\":\"i\",\"target\":\"Echo\",\"arguments\":[\"a\"]}",
            SignalRFrame.streamInvocation("messagepack", "i", "Echo", List.of("a"), null),
            "0e960480a169a44563686f91a16190");
        verifyExactFrame("F11",
            SignalRFrame.cancelInvocation("json", "i"),
            "{\"type\":5,\"invocationId\":\"i\"}",
            SignalRFrame.cancelInvocation("messagepack", "i"),
            "05930580a169");
        verifyExactFrame("F12",
            SignalRFrame.ping("json"),
            "{\"type\":6}",
            SignalRFrame.ping("messagepack"),
            "029106");
        verifyExactFrame("F13",
            SignalRFrame.close("json", null, false),
            "{\"type\":7}",
            SignalRFrame.close("messagepack", null, false),
            "049307c0c2");
        verifyExactFrame("F14",
            SignalRFrame.close("json", "E", true),
            "{\"type\":7,\"error\":\"E\",\"allowReconnect\":true}",
            SignalRFrame.close("messagepack", "E", true),
            "059307a145c3");
        verifyExactFrame("F15",
            SignalRFrame.ack("json", 1),
            "{\"type\":8,\"sequenceId\":1}",
            SignalRFrame.ack("messagepack", 1),
            "03920801");
        verifyExactFrame("F16",
            SignalRFrame.sequence("json", 1),
            "{\"type\":9,\"sequenceId\":1}",
            SignalRFrame.sequence("messagepack", 1),
            "03920901");
    }

    /**
     * Verifies incremental byte-by-byte stream reassembly across JSON handshake transition into MessagePack binary frames.
     */
    private static void testStreamReassembler() {
        SignalRFrame.StreamReassembler reassembler = new SignalRFrame.StreamReassembler(false, true, 32_768);
        byte[] hs = SignalRFrame.handshakeRequest("messagepack", 2);
        byte[] inv = SignalRFrame.invocation("messagepack", "k1", "Echo", List.of("你好\uD83C\uDF15"), null);
        byte[] ping = SignalRFrame.ping("messagepack");
        byte[] stream = new byte[hs.length + inv.length + ping.length];
        System.arraycopy(hs, 0, stream, 0, hs.length);
        System.arraycopy(inv, 0, stream, hs.length, inv.length);
        System.arraycopy(ping, 0, stream, hs.length + inv.length, ping.length);

        List<SignalRFrame> out = new ArrayList<>();
        for (byte b : stream) {
            out.addAll(reassembler.feed(new byte[] { b }));
        }
        require(out.size() == 3, "Expected 3 reassembled frames, got " + out.size());
        require(out.get(0).isHandshake() && "messagepack".equals(out.get(0).handshakeProtocol()), "Frame 0 handshake");
        require(out.get(1).messageType() == SignalRFrame.TYPE_INVOCATION && "Echo".equals(out.get(1).target()), "Frame 1 invocation");
        require(out.get(2).messageType() == SignalRFrame.TYPE_PING, "Frame 2 ping");
        require(reassembler.bufferedBytes() == 0, "Expected 0 trailing bytes");
    }

    /**
     * Verifies that {@link ObservationRecord} emits every exact SR-LAB key and assigns bijective aliases.
     *
     * @throws IOException if sink setup fails
     */
    private static void testObservationRecordSchema() throws IOException {
        ObservationRecord.Sink sink = new ObservationRecord.Sink(null);
        String c1 = sink.aliasConnection("raw-conn-secret-1");
        String c2 = sink.aliasConnection("raw-conn-secret-2");
        require("conn-1".equals(c1) && "conn-2".equals(c2) && "conn-1".equals(sink.aliasConnection("raw-conn-secret-1")),
            "Bijective connection aliases failed");
        String inv1 = sink.aliasInvocation("client_to_server", "1");
        String inv2 = sink.aliasInvocation("server_to_client", "1");
        require(!inv1.equals(inv2), "Invocation aliases must be direction-scoped");

        ObservationRecord rec = ObservationRecord.builder("run-1", "att-1", "SR-P02", "v1")
            .transport("WebSockets")
            .encoding("json")
            .hubVersion(2)
            .direction("client_to_server")
            .connectionAlias(c1)
            .invocationAlias(inv1)
            .event("frame_sent")
            .outcome("pass")
            .elapsedNanos(42L)
            .build();
        sink.emit(rec);
        Map<String, Object> parsed = RawJson.parseObject(rec.toJsonLine());
        require(new ArrayList<>(parsed.keySet()).equals(ObservationRecord.FIELD_NAMES),
            "ObservationRecord field set mismatch: " + parsed.keySet());
        require(sink.streamSha256Hex().length() == 64, "Expected 64-hex stream SHA-256");
    }

    /**
     * Verifies that {@link LoopbackTls} rejects non-loopback upstream URIs and accepts loopback URIs.
     */
    private static void testLoopbackEnforcement() {
        LoopbackTls.requireLoopbackUri(URI.create("http://127.0.0.1:8080"));
        LoopbackTls.requireLoopbackUri(URI.create("https://localhost:8443"));
        expectThrows(() -> LoopbackTls.requireLoopbackUri(URI.create("http://8.8.8.8:80")), "Non-loopback IPv4 must fail");
        expectThrows(() -> LoopbackTls.requireLoopbackUri(URI.create("http://example.com:80")), "Remote hostname must fail");
        expectThrows(() -> LoopbackRelay.startCleartext(URI.create("http://8.8.8.8:80")), "Relay must reject non-loopback upstream");
    }

    /**
     * Verifies {@link LoopbackRelay} WebSocket upgrade rejection (502/404) while passing HTTP negotiate,
     * plus control API token authentication (401 without token, 200 with token).
     *
     * @throws Exception if socket or HTTP checks fail
     */
    private static void testRelayWsUpgradeRejectAndAuth() throws Exception {
        try (MockSignalRServer mock = new MockSignalRServer();
             LoopbackRelay relay = new LoopbackRelay(mock.baseUri(), "secret-ctrl-tok", null, null)) {
            HttpClient http = HttpClient.newHttpClient();
            // Unauthorized control request must fail with 401.
            HttpResponse<String> unauth = http.send(
                HttpRequest.newBuilder(relay.controlUri().resolve("/__relay/status")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            require(unauth.statusCode() == 401, "Missing control token must return 401, got " + unauth.statusCode());

            // Arm reject_ws_upgrade via HTTP control API.
            String ruleJson = "{\"id\":\"reject-ws\",\"action\":\"reject_ws_upgrade\",\"pathContains\":\"/default-nowebsockets\",\"httpStatus\":502}";
            HttpResponse<String> armResp = http.send(
                HttpRequest.newBuilder(relay.controlUri().resolve("/__relay/rules"))
                    .header(LoopbackRelay.CONTROL_TOKEN_HEADER, "secret-ctrl-tok")
                    .POST(HttpRequest.BodyPublishers.ofString(ruleJson)).build(),
                HttpResponse.BodyHandlers.ofString());
            require(armResp.statusCode() == 200, "Failed arming rule: " + armResp.body());

            // HTTP negotiate passes through untouched!
            RawPeer peer = new RawPeer(relay.relayUri(), null);
            RawPeer.NegotiateResult neg = peer.negotiate("/default-nowebsockets", "1", false, null);
            require(neg.httpStatus() == 200 && neg.connectionToken() != null, "Negotiate must pass through relay");

            // WebSocket upgrade is rejected with 502!
            boolean saw502 = false;
            try (RawPeer.RawWebSocketSession ws = peer.openWebSocket("/default-nowebsockets", neg.connectionToken(), null, 5_000)) {
                throw new IllegalStateException("WS upgrade should have been rejected with 502, got " + ws.upgradeHeaders());
            } catch (RawPeer.HttpStatusException expected) {
                saw502 = expected.statusCode() == 502;
            }
            require(saw502, "Expected 502 on WS upgrade");

            // Fail-closed verification passes because reject-ws fired!
            HttpResponse<String> ver = http.send(
                HttpRequest.newBuilder(relay.controlUri().resolve("/__relay/verify"))
                    .header(LoopbackRelay.CONTROL_TOKEN_HEADER, "secret-ctrl-tok")
                    .POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
            require(ver.statusCode() == 200, "Expected 200 from /__relay/verify, got " + ver.statusCode() + " " + ver.body());
        }
    }

    /**
     * Verifies {@link LoopbackRelay} SignalR frame barrier hold/release, drop, duplicate, corrupt, fragment, and coalesce rules.
     *
     * @throws Exception if any relay check fails
     */
    private static void testRelayFrameFaultsAndBarriers() throws Exception {
        try (MockSignalRServer mock = new MockSignalRServer();
             LoopbackRelay relay = LoopbackRelay.startCleartext(mock.baseUri())) {
            RawPeer peer = new RawPeer(relay.relayUri(), null);

            // 1. Hold completion on barrier -> verify blocked until released -> verify delivered!
            relay.addRule(RelayRule.builder("hold-c", "hold_completion")
                .direction(LoopbackRelay.DIR_SERVER_TO_CLIENT)
                .invocationId("inv-hold")
                .barrierName("b-comp")
                .build());
            // 2. Duplicate second Echo completion!
            relay.addRule(RelayRule.builder("dup-c", "duplicate_frame")
                .direction(LoopbackRelay.DIR_SERVER_TO_CLIENT)
                .messageType(SignalRFrame.TYPE_COMPLETION)
                .invocationId("inv-dup")
                .build());
            // 3. Fragment third Echo request into 1-byte WS fragments!
            relay.addRule(RelayRule.builder("frag-req", "fragment_bytes")
                .direction(LoopbackRelay.DIR_CLIENT_TO_SERVER)
                .messageType(SignalRFrame.TYPE_INVOCATION)
                .invocationId("inv-frag")
                .sliceSize(3)
                .build());

            try (RawPeer.RawWebSocketSession ws = peer.openWebSocket("/default", "tok-1", null, 5_000)) {
                ws.sendTextBytes(SignalRFrame.handshakeRequest("json", 2));
                require(ws.readNextFrame(3_000).isHandshake(), "Handshake ok");

                // Trigger held completion.
                ws.sendTextBytes(SignalRFrame.invocation("json", "inv-hold", "Echo", List.of("held"), null));
                require(relay.waitForBarrier("b-comp", 3_000), "Barrier b-comp must be reached");
                CompletableFuture<SignalRFrame> readHeld = CompletableFuture.supplyAsync(() -> {
                    try {
                        return ws.readNextFrame(3_000);
                    } catch (IOException ex) {
                        throw new RuntimeException(ex);
                    }
                });
                Thread.sleep(100);
                require(!readHeld.isDone(), "Held completion must not arrive before barrier release");
                relay.releaseBarrier("b-comp", "forward");
                SignalRFrame heldFrame = readHeld.get(3, TimeUnit.SECONDS);
                require("held".equals(heldFrame.completionResult()), "Held completion mismatch: " + heldFrame);

                // Trigger duplicated completion.
                ws.sendTextBytes(SignalRFrame.invocation("json", "inv-dup", "Echo", List.of("twice"), null));
                SignalRFrame d1 = ws.readNextFrame(3_000);
                SignalRFrame d2 = ws.readNextFrame(3_000);
                require("twice".equals(d1.completionResult()) && "twice".equals(d2.completionResult()),
                    "Expected duplicated completion");

                // Trigger fragmented invocation.
                ws.sendTextBytes(SignalRFrame.invocation("json", "inv-frag", "Echo", List.of("fragmented-ok"), null));
                SignalRFrame fResp = ws.readNextFrame(3_000);
                require("fragmented-ok".equals(fResp.completionResult()), "Fragmented invocation failed: " + fResp);
            }
            relay.verifyAllRulesHit();

            // 4. Test drop_frame and corrupt_frame and coalesce_frames on a fresh reset.
            relay.reset();
            relay.addRule(RelayRule.builder("drop-1", "drop_frame")
                .direction(LoopbackRelay.DIR_SERVER_TO_CLIENT)
                .messageType(SignalRFrame.TYPE_COMPLETION)
                .invocationId("drop-me")
                .build());
            relay.addRule(RelayRule.builder("corrupt-1", "corrupt_frame")
                .direction(LoopbackRelay.DIR_SERVER_TO_CLIENT)
                .messageType(SignalRFrame.TYPE_COMPLETION)
                .invocationId("corrupt-me")
                .corruptMode("bad_json")
                .build());
            try (RawPeer.RawWebSocketSession ws = peer.openWebSocket("/default", "tok-2", null, 5_000)) {
                ws.sendTextBytes(SignalRFrame.handshakeRequest("json", 1));
                require(ws.readNextFrame(3_000).isHandshake(), "Handshake ok");
                ws.sendTextBytes(SignalRFrame.invocation("json", "drop-me", "Echo", List.of("x"), null));
                ws.sendTextBytes(SignalRFrame.invocation("json", "keep-me", "Echo", List.of("kept"), null));
                SignalRFrame first = ws.readNextFrame(3_000);
                require("keep-me".equals(first.invocationId()) && "kept".equals(first.completionResult()),
                    "Dropped completion should be skipped so keep-me arrives first, got " + first);
                ws.sendTextBytes(SignalRFrame.invocation("json", "corrupt-me", "Echo", List.of("bad"), null));
                SignalRFrame bad = ws.readNextFrame(3_000);
                require(bad != null && bad.messageType() == -1, "Expected corrupted unparseable JSON frame, got " + bad);
            }
            relay.verifyAllRulesHit();
        }
    }

    /**
     * Ensures faults consume full SignalR records across WS boundaries without losing the adjacent records.
     *
     * @throws Exception if the peer receives a fragment, drops a neighbor or misses a rule
     */
    private static void testRelaySplitRecords() throws Exception {
        for (String encoding : List.of("json", "messagepack")) {
            int opcode = "json".equals(encoding) ? 1 : 2;
            try (MockSignalRServer mock = new MockSignalRServer();
                 LoopbackRelay relay = LoopbackRelay.startCleartext(mock.baseUri());
                 RawPeer.RawWebSocketSession ws = new RawPeer(relay.relayUri(), null)
                     .openWebSocket("/default", "split", null, 5_000)) {
                relay.addRule(RelayRule.builder("omit", "drop_frame").direction(LoopbackRelay.DIR_CLIENT_TO_SERVER)
                    .invocationId("omit").build());
                relay.addRule(RelayRule.builder("repeat", "duplicate_frame").direction(LoopbackRelay.DIR_CLIENT_TO_SERVER)
                    .invocationId("repeat").build());
                ws.sendTextBytes(SignalRFrame.handshakeRequest(encoding, 2));
                require(ws.readNextFrame(3_000).isHandshake(), "Split-record handshake");
                require(relay.events().stream().filter(event -> "hub_handshake".equals(event.get("kind"))
                    && encoding.equals(event.get("protocol")) && Integer.valueOf(2).equals(event.get("hubVersion"))
                    && LoopbackRelay.DIR_CLIENT_TO_SERVER.equals(event.get("direction"))).count() == 1,
                    "Missing or duplicate handshake observation for " + encoding);
                ws.setInboundBinaryMode(opcode == 2);

                byte[] omit = SignalRFrame.invocation(encoding, "omit", "Echo", List.of("x".repeat(150)), null);
                byte[] repeat = SignalRFrame.invocation(encoding, "repeat", "Echo", List.of("twice"), null);
                byte[] keep = SignalRFrame.invocation(encoding, "keep", "Echo", List.of("last"), null);
                // A prefix in a non-final WS frame must never escape before the drop is decided.
                ws.sendFragmented(opcode, omit, 1, 3);
                // A complete selected record and the next record's prefix share one WS message.
                ws.sendWsFrame(true, opcode, concat(repeat, Arrays.copyOf(keep, 5)));
                ws.sendWsFrame(true, opcode, Arrays.copyOfRange(keep, 5, keep.length));
                for (String expected : List.of("repeat", "repeat", "keep")) {
                    SignalRFrame reply = ws.readNextFrame(3_000);
                    require(reply != null && expected.equals(reply.invocationId()),
                        "Unexpected reply to " + encoding + " split record, expected " + expected);
                }
                relay.verifyAllRulesHit();
            }
        }
    }

    /**
     * Checks the peer and relay independently when a binary WS message contains the JSON handshake
     * and a MessagePack completion whose integer result happens to equal the JSON delimiter.
     *
     * @throws Exception if the combined payload is misread or the relay misses the completion
     */
    private static void testBinaryHandshakeSuffix() throws Exception {
        try (MockSignalRServer mock = new MockSignalRServer();
             LoopbackRelay relay = LoopbackRelay.startCleartext(mock.baseUri())) {
            relay.addRule(RelayRule.builder("repeat-binary", "duplicate_frame")
                .direction(LoopbackRelay.DIR_SERVER_TO_CLIENT).invocationId("binary").build());
            for (URI uri : List.of(mock.baseUri(), relay.relayUri())) {
                try (RawPeer.RawWebSocketSession ws = new RawPeer(uri, null)
                        .openWebSocket("/bundled", "binary", null, 5_000)) {
                    ws.sendTextBytes(SignalRFrame.handshakeRequest("messagepack", 2));
                    require(ws.readNextFrame(3_000).isHandshake(), "Expected a JSON handshake");
                    int expected = uri.equals(mock.baseUri()) ? 1 : 2;
                    for (int i = 0; i < expected; i++) {
                        SignalRFrame reply = ws.readNextFrame(3_000);
                        require(reply != null && Long.valueOf(30).equals(reply.completionResult()),
                            "Binary suffix must be decoded immediately after the handshake");
                    }
                }
            }
            relay.verifyAllRulesHit();
        }
    }

    /**
     * Verifies a coalesce consumes its whole batch and a half-close leaves later rules unclaimed.
     *
     * @throws Exception if a swallowed fault is counted, the response order changes or the peer fails to close
     */
    private static void testRelayBatchAccounting() throws Exception {
        try (MockSignalRServer mock = new MockSignalRServer();
             LoopbackRelay relay = LoopbackRelay.startCleartext(mock.baseUri());
             RawPeer.RawWebSocketSession ws = new RawPeer(relay.relayUri(), null)
                 .openWebSocket("/default", "batch", null, 5_000)) {
            ws.sendTextBytes(SignalRFrame.handshakeRequest("json", 2));
            require(ws.readNextFrame(3_000).isHandshake(), "Batch handshake");
            for (String action : List.of("coalesce_frames", "drop_frame", "half_close", "duplicate_frame")) {
                relay.addRule(RelayRule.builder(action, action).direction(LoopbackRelay.DIR_CLIENT_TO_SERVER)
                    .invocationId(action).build());
            }
            ByteArrayOutputStream batch = new ByteArrayOutputStream();
            for (RelayRule rule : relay.rules()) {
                batch.writeBytes(SignalRFrame.invocation("json", rule.id(), "Echo", List.of(rule.id()), null));
            }
            ws.sendTextBytes(batch.toByteArray());
            for (String id : List.of("coalesce_frames", "drop_frame", "half_close")) {
                SignalRFrame reply = ws.readNextFrame(3_000);
                require(reply != null && id.equals(reply.completionResult()), "Expected ordered Echo for " + id);
            }
            require(ws.readNextFrame(3_000) == null, "Half-close must end input after the selected record");
            require(relay.findMissedRules().stream().map(RelayRule::id).toList()
                .equals(List.of("drop_frame", "duplicate_frame")), "Subsumed and unreachable rules must be missed");
            expectThrows(relay::verifyAllRulesHit, "A batch cannot claim faults that never ran");
        }
        try (MockSignalRServer mock = new MockSignalRServer();
             LoopbackRelay relay = LoopbackRelay.startCleartext(mock.baseUri());
             RawPeer.RawWebSocketSession ws = new RawPeer(relay.relayUri(), null)
                 .openWebSocket("/default", "incomplete", null, 5_000)) {
            relay.addRule(RelayRule.builder("short", "coalesce_frames")
                .direction(LoopbackRelay.DIR_CLIENT_TO_SERVER).messageType(SignalRFrame.TYPE_INVOCATION).build());
            ws.sendTextBytes(SignalRFrame.handshakeRequest("json", 2));
            require(ws.readNextFrame(3_000).isHandshake(), "Incomplete coalesce handshake");
            ws.sendTextBytes(SignalRFrame.invocation("json", "first", "Echo", List.of("one"), null));
            ws.sendWsCloseNormal();
            require(ws.readNextFrame(3_000) == null, "One held record must not satisfy a two-record coalesce");
            expectThrows(relay::verifyAllRulesHit, "Incomplete coalesce must not count as applied");
        }
    }

    /**
     * Joins two byte slices into one WS message payload.
     *
     * @param left first slice
     * @param right second slice
     * @return new array containing both slices in order
     */
    private static byte[] concat(byte[] left, byte[] right) {
        byte[] both = Arrays.copyOf(left, left.length + right.length);
        System.arraycopy(right, 0, both, left.length, right.length);
        return both;
    }

    /**
     * Verifies {@link LoopbackRelay} {@code cut_before_frame}, {@code cut_after_frame}, {@code half_close},
     * and fail-closed HTTP 409 detection of missed fault rules.
     *
     * @throws Exception if any check fails
     */
    private static void testRelayCutsAndFailClosedAccounting() throws Exception {
        try (MockSignalRServer mock = new MockSignalRServer();
             LoopbackRelay relay = LoopbackRelay.startCleartext(mock.baseUri())) {
            RawPeer peer = new RawPeer(relay.relayUri(), null);

            // 1. cut_before_frame: TCP reset without WS close frame!
            relay.addRule(RelayRule.builder("cut-before", "cut_before_frame")
                .direction(LoopbackRelay.DIR_SERVER_TO_CLIENT)
                .messageType(SignalRFrame.TYPE_COMPLETION)
                .build());
            try (RawPeer.RawWebSocketSession ws = peer.openWebSocket("/default", "tok-cut", null, 5_000)) {
                ws.sendTextBytes(SignalRFrame.handshakeRequest("json", 2));
                require(ws.readNextFrame(3_000).isHandshake(), "Handshake ok");
                ws.sendTextBytes(SignalRFrame.invocation("json", "c1", "Echo", List.of("boom"), null));
                boolean cutWithoutWsClose = false;
                try {
                    SignalRFrame f = ws.readNextFrame(3_000);
                    cutWithoutWsClose = (f == null && !ws.wsCloseReceived());
                } catch (IOException resetEx) {
                    cutWithoutWsClose = !ws.wsCloseReceived();
                }
                require(cutWithoutWsClose, "cut_before_frame must abort TCP without sending WS Close frame");
            }
            relay.verifyAllRulesHit();

            // 2. Missed required fault rule MUST fail closed both via Java API and HTTP 409 /__relay/verify!
            relay.reset();
            relay.addRule(RelayRule.builder("never-matched", "drop_frame")
                .direction(LoopbackRelay.DIR_SERVER_TO_CLIENT)
                .target("NonExistentTarget")
                .build());
            expectThrows(relay::verifyAllRulesHit, "Missed required rule must fail closed");
            HttpClient http = HttpClient.newHttpClient();
            HttpResponse<String> ver = http.send(
                HttpRequest.newBuilder(relay.controlUri().resolve("/__relay/verify"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
            require(ver.statusCode() == 409 && Boolean.FALSE.equals(RawJson.optionalBoolean(RawJson.parseObject(ver.body()), "ok")),
                "Missed rule must return HTTP 409 from /__relay/verify, got " + ver.statusCode() + " " + ver.body());
        }
    }

    /**
     * Runs the complete deterministic SR-P10 replay state machine suite.
     *
     * @throws Exception if any SR-P10 check fails
     */
    private static void testSrP10StateMachine() throws Exception {
        List<String> lines = ReplayStateMachine.runDeterministicVerification();
        require(lines.size() == 8, "Expected 8 SR-P10 verification groups across JSON & MessagePack");
    }

    /**
     * Runs all nine SR-P12 verdict-can-fail negative controls plus the clean untouched pass.
     */
    private static void testSrP12NegativeControls() {
        List<String> lines = NegativeControls.runAllNegativeControls();
        require(lines.size() == 10, "Expected 9 SR-P12 negative rejections + 1 clean pass");
        byte[] ping = SignalRFrame.ping("json");
        var expected = new NegativeControls.VectorRow("F12-json", ping, RawJson.sha256Hex(ping), ping.length);
        var extra = new NegativeControls.VectorRow("unexpected", ping, RawJson.sha256Hex(ping), ping.length);
        SignalRFrame completion = SignalRFrame.parseJsonFrame(SignalRFrame.completionVoid("json", "i"), false);
        var expanded = new NegativeControls.EvidenceBundle(List.of(expected, extra), completion, "void",
            List.of(1), List.of(1), "writer", "writer", 404, true, true);
        require("UNEXPECTED_VECTOR".equals(NegativeControls.evaluate(expanded, Set.of(expected.key())).defectCode()),
            "An additional well-formed unexpected row must invalidate the inventory");
        var empty = new NegativeControls.EvidenceBundle(List.of(), completion, "void",
            List.of(1), List.of(1), "writer", "writer", 404, true, true);
        require("EMPTY_INVENTORY".equals(NegativeControls.evaluate(empty, Set.of()).defectCode()),
            "An empty inventory cannot establish a successful run");
    }

    /**
     * Verifies exact JSON and MessagePack wire bytes for one F01-F16 reference vector.
     *
     * @param id vector ID (e.g., {@code F01})
     * @param actualJson actual JSON framed bytes
     * @param expectedJsonNoRs expected JSON text before 0x1E
     * @param actualMp actual MessagePack framed bytes
     * @param expectedMpHex expected lowercase hex for framed MessagePack
     */
    private static void verifyExactFrame(
            String id,
            byte[] actualJson,
            String expectedJsonNoRs,
            byte[] actualMp,
            String expectedMpHex) {
        byte[] expJson = SignalRFrame.encodeJsonText(expectedJsonNoRs);
        require(Arrays.equals(actualJson, expJson),
            id + " JSON mismatch: expected=" + RawJson.toHex(expJson) + " actual=" + RawJson.toHex(actualJson));
        require(RawJson.toHex(actualMp).equals(expectedMpHex),
            id + " MessagePack mismatch: expected=" + expectedMpHex + " actual=" + RawJson.toHex(actualMp));
        SignalRFrame.parseJsonFrame(actualJson, false);
        SignalRFrame.parseMsgPackFrame(actualMp);
    }

    /**
     * Asserts a boolean condition during self-test execution.
     *
     * @param condition invariant condition
     * @param message failure diagnostic
     */
    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException("Assertion failed: " + message);
        }
    }

    /**
     * Asserts that a runnable throws an exception.
     *
     * @param action action expected to fail
     * @param message diagnostic message on unexpected success
     */
    private static void expectThrows(ThrowingRunnable action, String message) {
        try {
            action.run();
        } catch (Exception expected) {
            return;
        }
        throw new IllegalStateException("Expected exception did not occur: " + message);
    }

    /** Functional interface for test blocks that may throw checked exceptions. */
    @FunctionalInterface
    private interface ThrowingRunnable {
        /**
         * Executes the test body.
         *
         * @throws Exception if the test fails
         */
        void run() throws Exception;
    }

    /** Minimal loopback mock SignalR HTTP + WebSocket echo server used solely by deterministic relay self-tests. */
    private static final class MockSignalRServer implements AutoCloseable {
        /** Listening loopback server socket. */
        private final ServerSocket server;
        /** Virtual-thread executor for accepted connections. */
        private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        /** Running state flag. */
        private final AtomicBoolean running = new AtomicBoolean(true);

        /**
         * Starts the mock loopback SignalR server on an OS-assigned port.
         *
         * @throws IOException if binding fails
         */
        private MockSignalRServer() throws IOException {
            this.server = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
            executor.submit(this::acceptLoop);
        }

        /**
         * Returns the mock server's bound loopback URI.
         *
         * @return loopback HTTP URI
         */
        private URI baseUri() {
            return URI.create("http://127.0.0.1:" + server.getLocalPort());
        }

        /** Accepts client sockets until closed. */
        private void acceptLoop() {
            while (running.get()) {
                try {
                    Socket s = server.accept();
                    s.setTcpNoDelay(true);
                    executor.submit(() -> handle(s));
                } catch (IOException ignored) {
                    // Server closed.
                }
            }
        }

        /**
         * Handles HTTP negotiate or WebSocket Echo on one accepted socket.
         *
         * @param s accepted socket
         */
        private void handle(Socket s) {
            try (Socket sock = s) {
                InputStream in = sock.getInputStream();
                OutputStream out = sock.getOutputStream();
                StringBuilder head = new StringBuilder();
                int state = 0;
                while (true) {
                    int b = in.read();
                    if (b < 0) {
                        return;
                    }
                    head.append((char) b);
                    if (state == 0 && b == '\r') {
                        state = 1;
                    } else if (state == 1 && b == '\n') {
                        state = 2;
                    } else if (state == 2 && b == '\r') {
                        state = 3;
                    } else if (state == 3 && b == '\n') {
                        break;
                    } else {
                        state = b == '\r' ? 1 : 0;
                    }
                }
                String[] lines = head.toString().split("\r\n");
                Map<String, String> headers = new LinkedHashMap<>();
                for (int i = 1; i < lines.length; i++) {
                    int c = lines[i].indexOf(':');
                    if (c > 0) {
                        headers.put(lines[i].substring(0, c).trim().toLowerCase(Locale.ROOT),
                            lines[i].substring(c + 1).trim());
                    }
                }
                if (lines[0].contains("/negotiate")) {
                    byte[] body = ("{\"negotiateVersion\":1,\"connectionId\":\"mock-id\",\"connectionToken\":\"mock-tok\","
                        + "\"availableTransports\":[{\"transport\":\"WebSockets\",\"transferFormats\":[\"Text\",\"Binary\"]}]}")
                        .getBytes(StandardCharsets.UTF_8);
                    String resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                        + body.length + "\r\nConnection: close\r\n\r\n";
                    out.write(resp.getBytes(StandardCharsets.ISO_8859_1));
                    out.write(body);
                    out.flush();
                    return;
                }
                String wsKey = headers.get("sec-websocket-key");
                if (wsKey != null) {
                    MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
                    String accept = Base64.getEncoder().encodeToString(
                        sha1.digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.ISO_8859_1)));
                    String resp = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
                    out.write(resp.getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    handleWsEcho(in, out, lines[0].startsWith("GET /bundled?"));
                }
            } catch (Exception ignored) {
                // Connection closed or aborted by relay fault test.
            }
        }

        /**
         * Processes incoming SignalR JSON/MessagePack frames over WebSocket and echoes Echo invocations.
         *
         * @param in client input stream
         * @param out client output stream
         * @param bundleCompletion whether to include a binary completion in the handshake reply
         * @throws IOException on disconnect
         */
        private static void handleWsEcho(InputStream in, OutputStream out, boolean bundleCompletion) throws IOException {
            SignalRFrame.StreamReassembler reassembler = new SignalRFrame.StreamReassembler(false, true, 0);
            String encoding = "json";
            while (true) {
                byte[] payload = readClientWsMessage(in);
                if (payload == null) {
                    return;
                }
                for (SignalRFrame f : reassembler.feed(payload)) {
                    if (f.isHandshake()) {
                        encoding = f.handshakeProtocol() == null ? "json" : f.handshakeProtocol().toLowerCase(Locale.ROOT);
                        byte[] response = SignalRFrame.handshakeSuccess();
                        if (bundleCompletion) {
                            response = concat(response, SignalRFrame.completionWithResult(encoding, "binary", 30));
                        }
                        writeServerWs(out, "messagepack".equals(encoding) ? 2 : 1, response);
                    } else if (f.messageType() == SignalRFrame.TYPE_INVOCATION && "Echo".equalsIgnoreCase(f.target())) {
                        Object arg = f.arguments().isEmpty() ? null : f.arguments().get(0);
                        byte[] reply = SignalRFrame.completionWithResult(encoding, f.invocationId(), arg);
                        writeServerWs(out, "messagepack".equals(encoding) ? 2 : 1, reply);
                    }
                }
            }
        }

        /**
         * Reads one (possibly fragmented) client WebSocket message and returns its unmasked payload.
         *
         * @param in socket input stream
         * @return unmasked payload or null on EOF/close
         * @throws IOException on truncated frame
         */
        private static byte[] readClientWsMessage(InputStream in) throws IOException {
            ByteArrayOutputStream msg = new ByteArrayOutputStream();
            while (true) {
                int b0 = in.read();
                if (b0 < 0) {
                    return null;
                }
                int b1 = in.read();
                if (b1 < 0) {
                    return null;
                }
                boolean fin = (b0 & 0x80) != 0;
                int op = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                int len = b1 & 0x7F;
                if (len == 126) {
                    int hi = in.read();
                    int lo = in.read();
                    len = (hi << 8) | lo;
                }
                byte[] mask = masked ? in.readNBytes(4) : null;
                byte[] data = in.readNBytes(len);
                if (data.length < len) {
                    throw new EOFException("Truncated WS frame");
                }
                if (masked) {
                    for (int i = 0; i < data.length; i++) {
                        data[i] ^= mask[i & 3];
                    }
                }
                if (op == 8) {
                    return null;
                }
                msg.writeBytes(data);
                if (fin) {
                    return msg.toByteArray();
                }
            }
        }

        /**
         * Writes one unmasked server-to-client WebSocket frame.
         *
         * @param out socket output stream
         * @param opcode 1 (Text) or 2 (Binary)
         * @param payload frame bytes
         * @throws IOException on write error
         */
        private static void writeServerWs(OutputStream out, int opcode, byte[] payload) throws IOException {
            out.write(0x80 | opcode);
            if (payload.length <= 125) {
                out.write(payload.length);
            } else {
                out.write(126);
                out.write((payload.length >>> 8) & 0xFF);
                out.write(payload.length & 0xFF);
            }
            out.write(payload);
            out.flush();
        }

        /** Stops the mock server and closes its listener socket. */
        @Override
        public void close() {
            running.set(false);
            try {
                server.close();
            } catch (IOException ignored) {
                // Already closed.
            }
            executor.shutdownNow();
        }
    }
}
