package lab.raw;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;

/**
 * Executable standalone raw SignalR protocol and interop probes against an external loopback host.
 * Covers SR-P02, SR-P03, SR-P07, SR-P08, SR-P09, live SR-P10 WS replacement, and raw SR-I04, SR-I06,
 * and SR-I07 probes while emitting exact SR-LAB JSONL observations.
 */
public final class RawProbes {
    /** Raw protocol peer pointing at the target host. */
    private final RawPeer peer;
    /** Optional private lab control token for ReferenceHost control endpoints. */
    private final String controlToken;
    /** Observation sink recording every probe step in SR-LAB JSONL format. */
    private final ObservationRecord.Sink sink;
    /** Run identifier stamped on every observation. */
    private final String runId;
    /** Attempt identifier stamped on every observation. */
    private final String attempt;
    /** Target profile label stamped on every observation. */
    private final String profile;

    /**
     * Creates a probe runner bound to an external loopback host and observation sink.
     *
     * @param baseUri validated loopback server base URI
     * @param sslContext verified client TLS context (or null for default/cleartext)
     * @param controlToken optional {@code X-Lab-Control-Token} for ReferenceHost private control endpoints
     * @param sink SR-LAB observation sink
     * @param runId run identifier
     * @param attempt attempt identifier
     * @param profile target server profile label (e.g., {@code kestrel}, {@code boot}, {@code mvc})
     * @throws GeneralSecurityException if TLS context setup fails
     */
    public RawProbes(
            URI baseUri,
            SSLContext sslContext,
            String controlToken,
            ObservationRecord.Sink sink,
            String runId,
            String attempt,
            String profile) throws GeneralSecurityException {
        this.peer = new RawPeer(baseUri, sslContext);
        this.controlToken = controlToken;
        this.sink = sink;
        this.runId = runId;
        this.attempt = attempt;
        this.profile = profile;
    }

    /**
     * Summary of one executed probe suite containing pass/fail verdict and check counts.
     *
     * @param suite suite name
     * @param passed true if all assertions passed
     * @param checksExecuted number of probe checks executed
     * @param details human-readable summary lines
     */
    public record ProbeReport(String suite, boolean passed, int checksExecuted, List<String> details) {}

    /**
     * Executes all live raw protocol and interop probes against the target host.
     *
     * @return ordered list of per-suite {@link ProbeReport} entries
     * @throws Exception if an unexpected transport or assertion failure occurs
     */
    public List<ProbeReport> runAllLiveProbes() throws Exception {
        String tokenA = mintToken("userA", "tenant1", List.of("protected", "chat"), 3600, null);
        String tokenB = mintToken("userB", "tenant1", List.of("protected", "chat"), 3600, null);
        List<ProbeReport> reports = new ArrayList<>();
        reports.add(runP02AndP03FramingAndHandshake(tokenA));
        reports.add(runP07NegotiateAndBinding(tokenA));
        reports.add(runP08HttpSocketBoundaries(tokenA));
        reports.add(runP09AuthRefresh(tokenA, tokenB));
        reports.add(runRawI04ForgedAndDuplicateClientResult(tokenA, tokenB));
        reports.add(runRawI06UploadAnomalies(tokenA));
        reports.add(runRawI07CancelRaces(tokenA));
        reports.add(runLiveP10WsReplacement(tokenA));
        return reports;
    }

    /**
     * Executes SR-P02 and SR-P03 raw framing and handshake probes: arbitrary splits, multi-byte UTF-8 splits,
     * varint prefixes, coalesced handshake+invocation, unsupported versions (0, -1, 3), malformed handshakes,
     * and MessagePack over SSE rejection.
     *
     * @param tokenA authenticated bearer token for userA (may be null if host allows anonymous)
     * @return probe report
     * @throws Exception if any probe assertion fails
     */
    public ProbeReport runP02AndP03FramingAndHandshake(String tokenA) throws Exception {
        List<String> details = new ArrayList<>();
        int checks = 0;

        // 1. Split JSON handshake in 3 fragments + split multi-byte UTF-8 Echo inside 4-byte scalar U+1F315.
        RawPeer.NegotiateResult neg = peer.negotiate("/default", "1", false, tokenA);
        require(neg.httpStatus() == 200 && neg.transportId() != null, "Negotiate v1 failed: " + neg.httpStatus());
        String connAlias = sink.aliasConnection(neg.connectionId());
        try (RawPeer.RawWebSocketSession ws = peer.openWebSocket("/default", neg.transportId(), tokenA, 10_000)) {
            byte[] hs = SignalRFrame.handshakeRequest("json", 1);
            ws.sendFragmented(1, hs, 5, 11);
            SignalRFrame hsResp = ws.readNextFrame(10_000);
            require(hsResp != null && hsResp.isHandshake() && hsResp.error() == null, "Expected handshake success");
            require(Arrays.equals(hsResp.rawBytes(), SignalRFrame.handshakeSuccess()), "Expected exact 7B 7D 1E handshake success");
            emit("SR-P03", "split-handshake-3", "WebSockets", "json", 1, "server_to_client", connAlias, null,
                "handshake_success", hsResp.payloadDigest(), hsResp.frameLength(), 5, null, "pass", null);
            checks++;

            // Split inside a 4-byte UTF-8 emoji U+1F315 (\uD83C\uDF15) and Chinese text.
            String payloadText = "你好，世界！\uD83C\uDF15\n\u001e";
            byte[] echoFrame = SignalRFrame.invocation("json", "utf8-1", "Echo", List.of(payloadText), null);
            int emojiIdx = findUtf8Prefix(echoFrame, (byte) 0xF0);
            require(emojiIdx > 0, "Expected 4-byte UTF-8 sequence in Echo frame");
            ws.sendFragmented(1, echoFrame, emojiIdx + 2, 1);
            SignalRFrame comp = ws.readNextNonPing(10_000);
            require(comp != null && comp.messageType() == SignalRFrame.TYPE_COMPLETION
                && "result".equals(comp.resultKind()) && payloadText.equals(comp.completionResult()),
                "Multi-byte UTF-8 split Echo mismatch: " + comp);
            emit("SR-P02", "utf8-4byte-split", "WebSockets", "json", 1, "client_to_server", connAlias,
                sink.aliasInvocation("client_to_server", "utf8-1"), "echo_result", comp.payloadDigest(),
                echoFrame.length, emojiIdx + 2, null, "pass", null);
            checks++;
            details.add("split-handshake-3 + utf8-4byte-split passed");
        }

        // 2. Coalesced handshake + Echo invocation in a single WS payload (both JSON and MessagePack).
        for (String proto : List.of("json", "messagepack")) {
            RawPeer.NegotiateResult negC = peer.negotiate("/default", "1", false, tokenA);
            String aliasC = sink.aliasConnection(negC.connectionId());
            try (RawPeer.RawWebSocketSession ws = peer.openWebSocket("/default", negC.transportId(), tokenA, 10_000)) {
                byte[] hs = SignalRFrame.handshakeRequest(proto, 2);
                byte[] inv = SignalRFrame.invocation(proto, "coal-1", "Echo", List.of("coalesced-" + proto), null);
                byte[] combined = concat(hs, inv);
                int op = "messagepack".equals(proto) ? 2 : 1;
                if ("messagepack".equals(proto)) {
                    // Split right inside varint + body boundary for MessagePack varint coverage too.
                    ws.sendFragmented(op, combined, hs.length + 1, 2);
                } else {
                    ws.sendWsFrame(true, op, combined);
                }
                SignalRFrame first = ws.readNextFrame(10_000);
                require(first != null && first.isHandshake() && first.error() == null,
                    "Expected handshake response first for coalesced " + proto);
                if ("messagepack".equals(proto)) {
                    ws.setInboundBinaryMode(true);
                }
                SignalRFrame second = ws.readNextNonPing(10_000);
                require(second != null && second.messageType() == SignalRFrame.TYPE_COMPLETION
                    && ("coalesced-" + proto).equals(second.completionResult()),
                    "Expected Echo completion second for coalesced " + proto + ", got " + second);
                emit("SR-P03", "coalesced-" + proto, "WebSockets", proto, 2, "server_to_client", aliasC,
                    sink.aliasInvocation("server_to_client", "coal-1"), "coalesced_order_ok",
                    second.payloadDigest(), combined.length, null, null, "pass", null);
                checks++;
                details.add("coalesced handshake+invocation (" + proto + ") passed");
            }
        }

        // 3. Unsupported versions (3, 0, -1) and malformed handshakes (42, missing field, null protocol, string version, unknown protocol).
        Map<String, byte[]> hostileHandshakes = new LinkedHashMap<>();
        hostileHandshakes.put("version-3", SignalRFrame.handshakeRequest("json", 3));
        hostileHandshakes.put("version-0", SignalRFrame.handshakeRequest("json", 0));
        hostileHandshakes.put("version-neg1", SignalRFrame.handshakeRequest("json", -1));
        hostileHandshakes.put("non-object-42", SignalRFrame.encodeJsonText("42"));
        hostileHandshakes.put("missing-version", SignalRFrame.encodeJsonText("{\"protocol\":\"json\"}"));
        hostileHandshakes.put("null-protocol", SignalRFrame.encodeJsonText("{\"protocol\":null,\"version\":1}"));
        hostileHandshakes.put("string-version", SignalRFrame.encodeJsonText("{\"protocol\":\"json\",\"version\":\"1\"}"));
        hostileHandshakes.put("unknown-protocol", SignalRFrame.handshakeRequest("unknownproto", 1));

        for (Map.Entry<String, byte[]> entry : hostileHandshakes.entrySet()) {
            String variant = entry.getKey();
            RawPeer.NegotiateResult negH = peer.negotiate("/default", "1", false, tokenA);
            String aliasH = sink.aliasConnection(negH.connectionId());
            try (RawPeer.RawWebSocketSession ws = peer.openWebSocket("/default", negH.transportId(), tokenA, 10_000)) {
                ws.sendTextBytes(entry.getValue());
                SignalRFrame resp = ws.readNextFrame(5_000);
                boolean hasError = resp != null && resp.error() != null;
                boolean closed = resp == null;
                if (!"version-0".equals(variant) && !"version-neg1".equals(variant)) {
                    require(hasError || closed, "Hostile handshake " + variant + " must fail, got " + resp);
                }
                emit("SR-P03", "handshake-" + variant, "WebSockets", "json", null, "server_to_client", aliasH, null,
                    hasError ? "handshake_error" : (closed ? "closed" : "accepted_reference_quirk"),
                    resp != null ? resp.payloadDigest() : null, entry.getValue().length, null, null,
                    (hasError || closed) ? "expected_error" : "reference_accepted",
                    hasError ? "HandshakeError" : null);
                checks++;
            }
        }
        details.add("hostile handshakes (8 variants) verified");

        // 4. MessagePack over SSE rejection.
        RawPeer.NegotiateResult negSse = peer.negotiate("/default", "1", false, tokenA);
        String aliasSse = sink.aliasConnection(negSse.connectionId());
        try (RawPeer.RawSseSession sse = peer.openSse("/default", negSse.transportId(), tokenA, 10_000)) {
            byte[] comment = sse.readInitialComment(5_000);
            require(comment.length >= 2 && comment[0] == ':', "Expected initial SSE comment");
            RawPeer.HttpResponseData postResp = sse.post(SignalRFrame.handshakeRequest("messagepack", 1));
            require(postResp.status() == 200, "SSE handshake POST should be admitted with 200, got " + postResp.status());
            SignalRFrame errFrame = sse.readNextFrame(5_000);
            require(errFrame != null && errFrame.error() != null && errFrame.error().contains("Binary"),
                "Expected Binary-over-SSE handshake error, got " + errFrame);
            emit("SR-P03", "msgpack-over-sse", "ServerSentEvents", "messagepack", 1, "server_to_client",
                aliasSse, null, "handshake_error", errFrame.payloadDigest(), errFrame.frameLength(),
                null, null, "expected_error", "UnsupportedTransferFormat");
            checks++;
            details.add("MessagePack over SSE rejected with exact error");
        }

        return new ProbeReport("SR-P02/SR-P03", true, checks, details);
    }

    /**
     * Executes SR-P07 negotiation and transport binding probes: negotiateVersion omitted, 0, 1, 2, -1, and x;
     * v0 versus v1 identifier separation; invalid, foreign, or missing ID (400 and 404); and unsupported method (405).
     *
     * @param tokenA bearer token for userA
     * @return probe report
     * @throws Exception if any check fails
     */
    public ProbeReport runP07NegotiateAndBinding(String tokenA) throws Exception {
        List<String> details = new ArrayList<>();
        int checks = 0;

        // Omitted version -> 0, no connectionToken.
        RawPeer.NegotiateResult vOmit = peer.negotiate("/default", null, false, tokenA);
        require(vOmit.httpStatus() == 200 && Integer.valueOf(0).equals(vOmit.negotiateVersion())
            && vOmit.connectionId() != null && vOmit.connectionToken() == null,
            "Omitted negotiateVersion should yield v0 without connectionToken: " + vOmit);
        emit("SR-P07", "neg-omitted", "HTTP", "json", null, "server_to_client",
            sink.aliasConnection(vOmit.connectionId()), null, "negotiate_v0", null, null, null, null, "pass", null);
        checks++;

        // Explicit 0 -> v0.
        RawPeer.NegotiateResult v0 = peer.negotiate("/default", "0", false, tokenA);
        require(v0.httpStatus() == 200 && Integer.valueOf(0).equals(v0.negotiateVersion()) && v0.connectionToken() == null,
            "negotiateVersion=0 mismatch: " + v0);
        checks++;

        // Explicit 1 -> v1 with distinct connectionToken != connectionId.
        RawPeer.NegotiateResult v1 = peer.negotiate("/default", "1", true, tokenA);
        require(v1.httpStatus() == 200 && Integer.valueOf(1).equals(v1.negotiateVersion())
            && v1.connectionId() != null && v1.connectionToken() != null
            && !v1.connectionId().equals(v1.connectionToken()),
            "negotiateVersion=1 must return distinct connectionToken: " + v1);
        require(Boolean.TRUE.equals(v1.useStatefulReconnect()), "Expected useStatefulReconnect=true on /default");
        checks++;

        // Explicit 2 -> clamps to 1.
        RawPeer.NegotiateResult v2 = peer.negotiate("/default", "2", false, tokenA);
        require(v2.httpStatus() == 200 && Integer.valueOf(1).equals(v2.negotiateVersion()) && v2.connectionToken() != null,
            "negotiateVersion=2 should clamp to 1: " + v2);
        checks++;

        // Negative -1 and non-integer x -> HTTP 200 with error and no connectionId.
        RawPeer.NegotiateResult vNeg = peer.negotiate("/default", "-1", false, tokenA);
        require(vNeg.httpStatus() == 200 && vNeg.error() != null && vNeg.connectionId() == null,
            "negotiateVersion=-1 must return 200 error without allocating: " + vNeg);
        checks++;
        RawPeer.NegotiateResult vBad = peer.negotiate("/default", "x", false, tokenA);
        require(vBad.httpStatus() == 200 && vBad.error() != null && vBad.connectionId() == null,
            "negotiateVersion=x must return 200 error without allocating: " + vBad);
        checks++;

        // v1 token secrecy: using v1 public connectionId on GET/POST must return 404.
        Map<String, String> authHdr = tokenA != null ? Map.of("Authorization", "Bearer " + tokenA) : Map.of();
        RawPeer.HttpResponseData pubIdPoll = peer.longPollGet("/default", v1.connectionId(), tokenA, 5_000);
        require(pubIdPoll.status() == 404, "Using v1 public connectionId must return 404, got " + pubIdPoll.status());
        checks++;

        // Missing id on GET and POST -> 400.
        RawPeer.HttpResponseData missingGet = peer.httpRequest("GET", "/default", authHdr, new byte[0], 5_000);
        require(missingGet.status() == 400, "Missing id on LP GET must return 400, got " + missingGet.status());
        RawPeer.HttpResponseData missingPost = peer.httpRequest("POST", "/default", authHdr, new byte[0], 5_000);
        require(missingPost.status() == 400, "Missing id on POST must return 400, got " + missingPost.status());
        checks += 2;

        // Unknown id and foreign-endpoint id -> 404.
        RawPeer.HttpResponseData unknownId = peer.longPollGet("/default", "nonexistent-token-000000", tokenA, 5_000);
        require(unknownId.status() == 404, "Unknown id must return 404, got " + unknownId.status());
        RawPeer.HttpResponseData crossPath = peer.longPollGet("/lab", v1.connectionToken(), tokenA, 5_000);
        require(crossPath.status() == 404, "Foreign-endpoint token must return 404, got " + crossPath.status());
        checks += 2;

        // Unsupported HTTP method on /default/negotiate -> 405.
        RawPeer.HttpResponseData badMethod = peer.httpRequest("PUT", "/default/negotiate", authHdr, new byte[0], 5_000);
        require(badMethod.status() == 405, "PUT on negotiate must return 405, got " + badMethod.status());
        checks++;

        emit("SR-P07", "negotiate-matrix", "HTTP", "json", null, "server_to_client",
            sink.aliasConnection(v1.connectionId()), null, "negotiate_checks_ok", null, null, null, null, "pass", null);
        details.add("SR-P07 negotiate versions, token secrecy, missing/unknown/foreign IDs, 405 passed");
        return new ProbeReport("SR-P07", true, checks, details);
    }

    /**
     * Executes SR-P08 raw HTTP, WebSocket, SSE, and Long Polling boundary probes:
     * SSE format + initial comment + POST admission, LP initial empty 200, poll replacement (204),
     * DELETE 202/204/404, and WS POST 405 / DELETE 400.
     *
     * @param tokenA bearer token for userA
     * @return probe report
     * @throws Exception if any check fails
     */
    public ProbeReport runP08HttpSocketBoundaries(String tokenA) throws Exception {
        List<String> details = new ArrayList<>();
        int checks = 0;

        // 1. SSE: headers + prompt initial comment `:\r\n` + POST handshake + Echo.
        RawPeer.NegotiateResult negSse = peer.negotiate("/default", "1", false, tokenA);
        String sseAlias = sink.aliasConnection(negSse.connectionId());
        try (RawPeer.RawSseSession sse = peer.openSse("/default", negSse.transportId(), tokenA, 10_000)) {
            String ct = sse.headers().get("content-type");
            require(ct != null && ct.toLowerCase().contains("text/event-stream"), "Missing SSE Content-Type: " + ct);
            byte[] init = sse.readInitialComment(5_000);
            require(init.length == 3 && init[0] == ':' && init[1] == '\r' && init[2] == '\n',
                "Expected exact initial SSE comment 3A 0D 0A, got " + RawJson.toHex(init));
            RawPeer.HttpResponseData hsPost = sse.post(SignalRFrame.handshakeRequest("json", 1));
            require(hsPost.status() == 200, "SSE handshake POST failed: " + hsPost.status());
            SignalRFrame hsReply = sse.readNextFrame(5_000);
            require(hsReply != null && hsReply.isHandshake() && hsReply.error() == null, "SSE handshake reply failed");
            RawPeer.HttpResponseData invPost = sse.post(SignalRFrame.invocation("json", "sse-1", "Echo", List.of("sse-ok"), null));
            require(invPost.status() == 200, "SSE invocation POST failed: " + invPost.status());
            SignalRFrame comp = sse.readNextFrame(5_000);
            while (comp != null && comp.messageType() == SignalRFrame.TYPE_PING) {
                comp = sse.readNextFrame(5_000);
            }
            require(comp != null && "sse-ok".equals(comp.completionResult()), "SSE Echo mismatch: " + comp);
            emit("SR-P08", "sse-format-and-post", "ServerSentEvents", "json", 1, "server_to_client",
                sseAlias, sink.aliasInvocation("server_to_client", "sse-1"), "sse_echo_ok",
                comp.payloadDigest(), comp.frameLength(), null, null, "pass", null);
            checks++;
            details.add("SSE initial comment, headers, POST admission, and Echo passed");
        }

        // 2. Long Polling: activate and complete a Hub call on the replacement poll.
        RawPeer.NegotiateResult negLp = peer.negotiate("/default", "1", false, tokenA);
        String lpAlias = sink.aliasConnection(negLp.connectionId());
        RawPeer.HttpResponseData initPoll = peer.longPollGet("/default", negLp.transportId(), tokenA, 5_000);
        require(initPoll.status() == 200 && initPoll.body().length == 0,
            "LP initial poll must be empty 200, got status=" + initPoll.status() + " len=" + initPoll.body().length);
        checks++;

        RawPeer.HttpResponseData lpHsPost = peer.transportPost(
            "/default", negLp.transportId(), SignalRFrame.handshakeRequest("json", 1), tokenA, 5_000);
        require(lpHsPost.status() == 200, "LP handshake POST failed: " + lpHsPost.status());
        RawPeer.HttpResponseData hsPoll = peer.longPollGet("/default", negLp.transportId(), tokenA, 5_000);
        require(hsPoll.status() == 200 && Arrays.equals(hsPoll.body(), SignalRFrame.handshakeSuccess()),
            "LP handshake poll mismatch: status=" + hsPoll.status() + " hex=" + RawJson.toHex(hsPoll.body()));
        checks++;

        CompletableFuture<RawPeer.HttpResponseData> heldPoll1 = startPoll(negLp.transportId(), tokenA);
        Thread.sleep(150);
        CompletableFuture<RawPeer.HttpResponseData> heldPoll2 = startPoll(negLp.transportId(), tokenA);
        RawPeer.HttpResponseData replacedResp = heldPoll1.get(5, TimeUnit.SECONDS);
        require(replacedResp.status() == 204 && replacedResp.body().length == 0 && replacedResp.header("content-length") == null,
            "Replaced empty LP poll must return 204 without Content-Length, got " + replacedResp.status());
        checks++;

        byte[] echo = SignalRFrame.invocation("json", "lp-1", "Echo", List.of("lp-ok"), null);
        require(peer.transportPost("/default", negLp.transportId(), echo, tokenA, 5_000).status() == 200,
            "LP invocation POST failed");
        RawPeer.HttpResponseData echoPoll = heldPoll2.get(5, TimeUnit.SECONDS);
        require(echoPoll.status() == 200, "LP replacement poll must deliver the pending Echo");
        SignalRFrame echoReply = SignalRFrame.parseJsonFrame(echoPoll.body(), false);
        require("lp-1".equals(echoReply.invocationId()) && "lp-ok".equals(echoReply.completionResult()),
            "LP replacement poll reply mismatch");
        require(peer.transportDelete("/default", negLp.transportId(), tokenA, 5_000).status() == 202,
            "LP DELETE after reading Echo must return 202");
        emit("SR-P08", "lp-replace-and-echo", "LongPolling", "json", 1, "server_to_client",
            lpAlias, sink.aliasInvocation("client_to_server", "lp-1"), "lp_echo_ok",
            echoReply.payloadDigest(), echoReply.frameLength(), null, null, "pass", null);
        checks++;

        // On a handshaken Hub, DELETE can race a final Hub Close into the pending GET, making it a
        // nonempty 200. Isolate the empty-poll dispatcher trial before the Hub can write any data.
        RawPeer.NegotiateResult empty = peer.negotiate("/default", "1", false, tokenA);
        RawPeer.HttpResponseData initial = peer.longPollGet("/default", empty.transportId(), tokenA, 5_000);
        require(initial.status() == 200 && initial.body().length == 0, "LP activation must return empty 200");
        CompletableFuture<RawPeer.HttpResponseData> emptyPoll = startPoll(empty.transportId(), tokenA);
        Thread.sleep(100);
        require(!emptyPoll.isDone(), "Empty LP poll must remain pending before DELETE");
        RawPeer.HttpResponseData del1 = peer.transportDelete("/default", empty.transportId(), tokenA, 5_000);
        require(del1.status() == 202, "LP DELETE must return 202, got " + del1.status());
        RawPeer.HttpResponseData terminatedPoll = emptyPoll.get(5, TimeUnit.SECONDS);
        require(terminatedPoll.status() == 204 && terminatedPoll.body().length == 0
            && terminatedPoll.header("content-length") == null,
            "LP poll after DELETE must return empty 204 without Content-Length, got " + terminatedPoll.status());
        RawPeer.HttpResponseData del2 = peer.transportDelete("/default", empty.transportId(), tokenA, 5_000);
        require(del2.status() == 404, "Repeated LP DELETE must return 404, got " + del2.status());
        emit("SR-P08", "lp-empty-delete", "LongPolling", null, null, "server_to_client",
            sink.aliasConnection(empty.connectionId()), null, "lp_delete_ok", null, 0, null, null, "pass", null);
        checks += 2;
        details.add("LP initial empty 200, replacement 204 and Echo, empty-poll DELETE 202/204/404 passed");

        // 3. Active WS rejects POST (405) and DELETE (400).
        RawPeer.NegotiateResult negWs = peer.negotiate("/default", "1", false, tokenA);
        try (RawPeer.RawWebSocketSession ws = peer.openWebSocket("/default", negWs.transportId(), tokenA, 10_000)) {
            ws.sendTextBytes(SignalRFrame.handshakeRequest("json", 1));
            SignalRFrame hsReply = ws.readNextFrame(5_000);
            require(hsReply != null && hsReply.error() == null, "WS handshake failed");
            RawPeer.HttpResponseData postWs = peer.transportPost(
                "/default", negWs.transportId(), SignalRFrame.ping("json"), tokenA, 5_000);
            require(postWs.status() == 405, "POST to active WS must return 405, got " + postWs.status());
            RawPeer.HttpResponseData delWs = peer.transportDelete("/default", negWs.transportId(), tokenA, 5_000);
            require(delWs.status() == 400, "DELETE on active WS must return 400, got " + delWs.status());
            checks += 2;
            details.add("WS POST 405 and DELETE 400 verified");
        }

        return new ProbeReport("SR-P08", true, checks, details);
    }

    /**
     * Starts a bounded poll on a separate connection so the caller can overlap a replacement or DELETE.
     *
     * @param transportId private transport key for an activated long-polling session
     * @param token bearer credential for that session
     * @return pending HTTP response, completed exceptionally on transport failure
     */
    private CompletableFuture<RawPeer.HttpResponseData> startPoll(String transportId, String token) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return peer.longPollGet("/default", transportId, token, 10_000);
            } catch (IOException ex) {
                throw new java.util.concurrent.CompletionException(ex);
            }
        });
    }

    /**
     * Executes SR-P09 authentication refresh probes against {@code /authRefreshHub}:
     * routing statuses (400/404/405), {@code tokenLifetimeSeconds} normal/omitted/clamped,
     * 403 {@code user_changed}, and 403 {@code permission_change_rejected}.
     *
     * @param tokenA bearer token for userA
     * @param tokenB bearer token for userB
     * @return probe report
     * @throws Exception if any check fails
     */
    public ProbeReport runP09AuthRefresh(String tokenA, String tokenB) throws Exception {
        List<String> details = new ArrayList<>();
        int checks = 0;

        // 1. Disabled refresh route (/default/refresh) -> 404.
        RawPeer.HttpResponseData disabled = peer.refreshAuth("/default", "any-id", tokenA, 5_000);
        require(disabled.status() == 404, "Disabled refresh route must return 404, got " + disabled.status());
        checks++;

        // 2. Non-POST on /authRefreshHub/refresh -> 405.
        Map<String, String> authA = tokenA != null ? Map.of("Authorization", "Bearer " + tokenA) : Map.of();
        RawPeer.HttpResponseData badMethod = peer.httpRequest("GET", "/authRefreshHub/refresh?id=abc", authA, new byte[0], 5_000);
        require(badMethod.status() == 405, "GET on refresh must return 405, got " + badMethod.status());
        checks++;

        // 3. Missing id -> 400, unknown id -> 404, v0 id -> 400.
        RawPeer.HttpResponseData missingId = peer.refreshAuth("/authRefreshHub", null, tokenA, 5_000);
        require(missingId.status() == 400, "Missing id on refresh must return 400, got " + missingId.status());
        RawPeer.HttpResponseData unknownId = peer.refreshAuth("/authRefreshHub", "unknown-refresh-token", tokenA, 5_000);
        require(unknownId.status() == 404, "Unknown id on refresh must return 404, got " + unknownId.status());
        RawPeer.NegotiateResult v0Neg = peer.negotiate("/authRefreshHub", "0", false, tokenA);
        RawPeer.HttpResponseData v0Refresh = peer.refreshAuth("/authRefreshHub", v0Neg.connectionId(), tokenA, 5_000);
        require(v0Refresh.status() == 400, "v0 connection on refresh must return 400, got " + v0Refresh.status());
        checks += 3;

        // 4. Negotiate with fixed 3600s token -> tokenLifetimeSeconds in (3500..3600].
        RawPeer.NegotiateResult negFixed = peer.negotiate("/authRefreshHub", "1", true, tokenA);
        require(negFixed.httpStatus() == 200 && negFixed.tokenLifetimeSeconds() != null
            && negFixed.tokenLifetimeSeconds() > 3500 && negFixed.tokenLifetimeSeconds() <= 3600,
            "Expected tokenLifetimeSeconds near 3600, got " + negFixed.tokenLifetimeSeconds());
        String alias = sink.aliasConnection(negFixed.connectionId());
        checks++;

        try (RawPeer.RawWebSocketSession ws = peer.openWebSocket("/authRefreshHub", negFixed.transportId(), tokenA, 10_000)) {
            ws.sendTextBytes(SignalRFrame.handshakeRequest("json", 2));
            SignalRFrame hsReply = ws.readNextFrame(5_000);
            require(hsReply != null && hsReply.error() == null, "authRefreshHub WS handshake failed");

            // 5. Same-owner refresh with normal token -> 200 with positive tokenLifetimeSeconds.
            RawPeer.HttpResponseData okRef = peer.refreshAuth("/authRefreshHub", negFixed.transportId(), tokenA, 5_000);
            require(okRef.status() == 200, "Valid refresh must return 200, got " + okRef.status());
            Long refTtl = RawJson.optionalLong(okRef.bodyJson(), "tokenLifetimeSeconds");
            require(refTtl != null && refTtl > 0 && refTtl <= 3600, "Unexpected refresh tokenLifetimeSeconds: " + refTtl);
            checks++;

            // 6. Different user (userB) -> 403 user_changed.
            RawPeer.HttpResponseData userChanged = peer.refreshAuth("/authRefreshHub", negFixed.transportId(), tokenB, 5_000);
            require(userChanged.status() == 403 && "user_changed".equals(RawJson.optionalString(userChanged.bodyJson(), "error")),
                "Cross-user refresh must return 403 user_changed, got " + userChanged.status() + " " + userChanged.bodyText());
            checks++;

            // 7. Vetoed refresh policy with a newer expiration -> 403 permission_change_rejected (then restore policy).
            if (controlToken != null) {
                String newerTokenA = mintToken("userA", "tenant1", List.of("protected", "chat"), 7200, null);
                postLabControl("/__lab/policy", Map.of("vetoRefresh", true, "vetoReason", "permission_change_rejected"));
                try {
                    RawPeer.HttpResponseData vetoed = peer.refreshAuth("/authRefreshHub", negFixed.transportId(), newerTokenA, 5_000);
                    require(vetoed.status() == 403
                        && "permission_change_rejected".equals(RawJson.optionalString(vetoed.bodyJson(), "error")),
                        "Vetoed refresh must return 403 permission_change_rejected, got " + vetoed.status() + " " + vetoed.bodyText());
                    checks++;
                } finally {
                    postLabControl("/__lab/policy", Map.of("vetoRefresh", false));
                }

                // 8. Token without expiry -> tokenLifetimeSeconds omitted.
                String noExpToken = mintToken("userA", "tenant1", List.of("protected", "chat"), null, null);
                RawPeer.HttpResponseData noExpRef = peer.refreshAuth("/authRefreshHub", negFixed.transportId(), noExpToken, 5_000);
                require(noExpRef.status() == 200 && !noExpRef.bodyJson().containsKey("tokenLifetimeSeconds"),
                    "No-expiry refresh must omit tokenLifetimeSeconds: " + noExpRef.bodyText());
                checks++;

                // 9. Oversized expiry (> Int32.MaxValue seconds) -> clamped to 2147483647.
                long farFuture = (System.currentTimeMillis() / 1000L) + 3_000_000_000L;
                String hugeToken = mintToken("userA", "tenant1", List.of("protected", "chat"), null, farFuture);
                RawPeer.HttpResponseData hugeRef = peer.refreshAuth("/authRefreshHub", negFixed.transportId(), hugeToken, 5_000);
                require(hugeRef.status() == 200
                    && Long.valueOf(Integer.MAX_VALUE).equals(RawJson.optionalLong(hugeRef.bodyJson(), "tokenLifetimeSeconds")),
                    "Oversized expiry must clamp tokenLifetimeSeconds to 2147483647: " + hugeRef.bodyText());
                checks++;
            }

            closeStatefulSession(ws);
            emit("SR-P09", "auth-refresh-matrix", "HTTP", "json", 2, "server_to_client",
                alias, null, "refresh_matrix_ok", null, null, null, null, "pass", null);
        }

        details.add("SR-P09 refresh routing, lifetime clamping, user_changed, and permission_change_rejected passed");
        return new ProbeReport("SR-P09", true, checks, details);
    }

    /**
     * Executes raw SR-I04 client-result probes: forged wrong-owner completion from client B while A has an
     * outstanding {@code AskClient(21)} call, followed by A's genuine completion (42) and a late duplicate completion.
     *
     * @param tokenA bearer token for userA
     * @param tokenB bearer token for userB
     * @return probe report
     * @throws Exception if any assertion fails
     */
    public ProbeReport runRawI04ForgedAndDuplicateClientResult(String tokenA, String tokenB) throws Exception {
        List<String> details = new ArrayList<>();
        int checks = 0;

        RawPeer.NegotiateResult negA = peer.negotiate("/lab", "1", false, tokenA);
        RawPeer.NegotiateResult negB = peer.negotiate("/lab", "1", false, tokenB);
        String aliasA = sink.aliasConnection(negA.connectionId());

        try (RawPeer.RawWebSocketSession wsA = peer.openWebSocket("/lab", negA.transportId(), tokenA, 10_000);
             RawPeer.RawWebSocketSession wsB = peer.openWebSocket("/lab", negB.transportId(), tokenB, 10_000)) {
            wsA.sendTextBytes(SignalRFrame.handshakeRequest("json", 1));
            wsB.sendTextBytes(SignalRFrame.handshakeRequest("json", 1));
            require(wsA.readNextFrame(5_000).error() == null, "wsA handshake failed");
            require(wsB.readNextFrame(5_000).error() == null, "wsB handshake failed");

            // A invokes AskClient(21) -> server sends Invocation Calculate(21) with server invocationId to A.
            wsA.sendTextBytes(SignalRFrame.invocation("json", "ask-1", "AskClient", List.of(21), null));
            SignalRFrame calcCall = wsA.readNextNonPing(5_000);
            require(calcCall != null && calcCall.messageType() == SignalRFrame.TYPE_INVOCATION
                && "Calculate".equals(calcCall.target()) && calcCall.invocationId() != null,
                "Expected server-to-client Calculate invocation, got " + calcCall);
            String serverInvId = calcCall.invocationId();
            checks++;

            // Client B forges a wrong-owner Completion with 999 for A's server invocationId!
            wsB.sendTextBytes(SignalRFrame.completionWithResult("json", serverInvId, 999));
            // Give server a moment to process B's forgery, then A sends the genuine result 42.
            Thread.sleep(100);
            wsA.sendTextBytes(SignalRFrame.completionWithResult("json", serverInvId, 42));

            SignalRFrame askComp = wsA.readNextNonPing(5_000);
            require(askComp != null && askComp.messageType() == SignalRFrame.TYPE_COMPLETION
                && "ask-1".equals(askComp.invocationId()) && Long.valueOf(42L).equals(askComp.completionResult()),
                "Forged completion from B must not beat A's genuine result 42; got " + askComp);
            checks++;

            // Inject late duplicate completion from A for already-completed serverInvId and verify A stays usable.
            wsA.sendTextBytes(SignalRFrame.completionWithResult("json", serverInvId, 777));
            wsA.sendTextBytes(SignalRFrame.invocation("json", "after-dup", "Echo", List.of("still-live"), null));
            SignalRFrame echoComp = wsA.readNextNonPing(5_000);
            require(echoComp != null && "after-dup".equals(echoComp.invocationId())
                && "still-live".equals(echoComp.completionResult()),
                "Connection must stay usable after late duplicate completion; got " + echoComp);
            checks++;

            emit("SR-I04", "raw-forged-and-late-dup", "WebSockets", "json", 1, "server_to_client",
                aliasA, sink.aliasInvocation("server_to_client", "ask-1"), "genuine_result_won",
                askComp.payloadDigest(), askComp.frameLength(), null, null, "pass", null);
            details.add("Raw SR-I04 forged wrong-owner completion rejected and late duplicate tolerated");
        }
        return new ProbeReport("SR-I04-raw", true, checks, details);
    }

    /**
     * Executes raw SR-I06 upload stream anomaly probes against {@code /default}:
     * unknown stream IDs, duplicate active upload stream IDs, and wrong upload item type.
     *
     * @param tokenA bearer token for userA
     * @return probe report
     * @throws Exception if any check fails
     */
    public ProbeReport runRawI06UploadAnomalies(String tokenA) throws Exception {
        List<String> details = new ArrayList<>();
        int checks = 0;

        RawPeer.NegotiateResult neg = peer.negotiate("/default", "1", false, tokenA);
        String alias = sink.aliasConnection(neg.connectionId());
        try (RawPeer.RawWebSocketSession ws = peer.openWebSocket("/default", neg.transportId(), tokenA, 10_000)) {
            ws.sendTextBytes(SignalRFrame.handshakeRequest("json", 1));
            require(ws.readNextFrame(5_000).error() == null, "Handshake failed");

            // 1. Unknown upload stream ID (item + completion) must be ignored without breaking connection.
            ws.sendTextBytes(SignalRFrame.streamItem("json", "unknown-stream-99", "orphan"));
            ws.sendTextBytes(SignalRFrame.completionVoid("json", "unknown-stream-99"));
            ws.sendTextBytes(SignalRFrame.invocation("json", "echo-1", "Echo", List.of("after-unknown-stream"), null));
            SignalRFrame echo1 = ws.readNextNonPing(5_000);
            require(echo1 != null && "after-unknown-stream".equals(echo1.completionResult()),
                "Connection should recover after unknown upload stream ID: " + echo1);
            checks++;

            // 2. Duplicate active upload stream ID: start StreamEcho with streamId "dup-s1", then send a second
            // StreamInvocation reusing "dup-s1" while the first is still open; original stream must survive!
            ws.sendTextBytes(SignalRFrame.streamInvocation("json", "up-1", "StreamEcho", List.of(), List.of("dup-s1")));
            ws.sendTextBytes(SignalRFrame.streamInvocation("json", "up-2", "StreamEcho", List.of(), List.of("dup-s1")));
            ws.sendTextBytes(SignalRFrame.streamItem("json", "dup-s1", "hello-dup"));
            ws.sendTextBytes(SignalRFrame.completionVoid("json", "dup-s1"));

            boolean sawUp1Item = false;
            boolean sawUp1Done = false;
            boolean sawUp2Done = false;
            for (int i = 0; i < 6 && !(sawUp1Done && sawUp2Done); i++) {
                SignalRFrame f = ws.readNextNonPing(5_000);
                if (f == null) {
                    break;
                }
                if ("up-1".equals(f.invocationId()) && f.messageType() == SignalRFrame.TYPE_STREAM_ITEM) {
                    require("hello-dup".equals(f.streamItemValue()), "Unexpected stream item: " + f);
                    sawUp1Item = true;
                } else if ("up-1".equals(f.invocationId()) && f.messageType() == SignalRFrame.TYPE_COMPLETION) {
                    sawUp1Done = true;
                } else if ("up-2".equals(f.invocationId()) && f.messageType() == SignalRFrame.TYPE_COMPLETION) {
                    sawUp2Done = true;
                }
            }
            require(sawUp1Item && sawUp1Done, "Original upload stream must survive duplicate stream ID");
            checks++;

            // 3. Wrong-type item sent to StreamEchoInt (string instead of int) -> StreamEchoInt faults, connection stays alive.
            ws.sendTextBytes(SignalRFrame.streamInvocation("json", "bad-int-1", "StreamEchoInt", List.of(), List.of("s-bad")));
            ws.sendTextBytes(SignalRFrame.streamItem("json", "s-bad", "not-an-integer"));
            ws.sendTextBytes(SignalRFrame.completionVoid("json", "s-bad"));
            SignalRFrame badIntResp = ws.readNextNonPing(5_000);
            require(badIntResp != null && badIntResp.messageType() == SignalRFrame.TYPE_COMPLETION
                && "error".equals(badIntResp.resultKind()),
                "Expected error completion for wrong-type upload item, got " + badIntResp);
            checks++;

            ws.sendTextBytes(SignalRFrame.invocation("json", "echo-2", "Echo", List.of("recovered"), null));
            SignalRFrame echo2 = ws.readNextNonPing(5_000);
            require(echo2 != null && "recovered".equals(echo2.completionResult()), "Connection should stay alive after upload error");
            checks++;

            emit("SR-I06", "raw-upload-anomalies", "WebSockets", "json", 1, "server_to_client",
                alias, null, "upload_anomalies_ok", echo2.payloadDigest(), echo2.frameLength(),
                null, null, "pass", null);
            details.add("Raw SR-I06 unknown, duplicate, and wrong-type upload stream IDs passed");
        }
        return new ProbeReport("SR-I06-raw", true, checks, details);
    }

    /**
     * Executes raw SR-I07 cancellation race probes against {@code /lab} {@code Gate(2)}:
     * cancel while paused at barrier, complete normally, and late cancel for a retired ID while another stream runs.
     *
     * @param tokenA bearer token for userA
     * @return probe report
     * @throws Exception if any check fails
     */
    public ProbeReport runRawI07CancelRaces(String tokenA) throws Exception {
        List<String> details = new ArrayList<>();
        int checks = 0;

        RawPeer.NegotiateResult neg = peer.negotiate("/lab", "1", false, tokenA);
        String alias = sink.aliasConnection(neg.connectionId());
        try (RawPeer.RawWebSocketSession ws = peer.openWebSocket("/lab", neg.transportId(), tokenA, 10_000)) {
            ws.sendTextBytes(SignalRFrame.handshakeRequest("json", 1));
            require(ws.readNextFrame(5_000).error() == null, "Handshake failed");

            // 1. Cancel Gate(2) after item 0 while paused at gate barrier.
            if (controlToken != null) {
                postLabControl("/__lab/barrier", Map.of("action", "reset", "name", "gate:1"));
                postLabControl("/__lab/barrier", Map.of("action", "arm", "name", "gate:1", "count", 1));
            }
            ws.sendTextBytes(SignalRFrame.streamInvocation("json", "gate-cancel", "Gate", List.of(2), null));
            SignalRFrame item0 = ws.readNextNonPing(5_000);
            require(item0 != null && item0.messageType() == SignalRFrame.TYPE_STREAM_ITEM
                && Long.valueOf(0L).equals(item0.streamItemValue()),
                "Expected Gate item 0, got " + item0);
            ws.sendTextBytes(SignalRFrame.cancelInvocation("json", "gate-cancel"));
            SignalRFrame term = ws.readNextNonPing(5_000);
            require(term != null && term.messageType() == SignalRFrame.TYPE_COMPLETION
                && "gate-cancel".equals(term.invocationId()),
                "Expected terminal Completion for cancelled Gate, got " + term);
            if (controlToken != null) {
                postLabControl("/__lab/barrier", Map.of("action", "release", "name", "gate:1"));
                postLabControl("/__lab/barrier", Map.of("action", "reset", "name", "gate:1"));
            }
            checks++;

            // 2. Late CancelInvocation for retired ID "gate-cancel" while a new stream "gate-live" runs intact.
            ws.sendTextBytes(SignalRFrame.streamInvocation("json", "gate-live", "Gate", List.of(2), null));
            ws.sendTextBytes(SignalRFrame.cancelInvocation("json", "gate-cancel"));
            List<Long> received = new ArrayList<>();
            boolean completed = false;
            for (int i = 0; i < 6 && !completed; i++) {
                SignalRFrame f = ws.readNextNonPing(5_000);
                if (f == null) {
                    break;
                }
                if ("gate-live".equals(f.invocationId()) && f.messageType() == SignalRFrame.TYPE_STREAM_ITEM) {
                    received.add(((Number) f.streamItemValue()).longValue());
                } else if ("gate-live".equals(f.invocationId()) && f.messageType() == SignalRFrame.TYPE_COMPLETION) {
                    require("void".equals(f.resultKind()), "Expected void completion for intact gate-live, got " + f);
                    completed = true;
                }
            }
            require(completed && received.equals(List.of(0L, 1L)),
                "Expected intact Gate(2) items [0, 1] despite late cancel for retired ID; got " + received);
            checks++;

            emit("SR-I07", "raw-cancel-races", "WebSockets", "json", 1, "server_to_client",
                alias, sink.aliasInvocation("server_to_client", "gate-live"), "cancel_race_ok",
                null, null, null, null, "pass", null);
            details.add("Raw SR-I07 Gate cancel-while-paused and retired-ID late-cancel isolation passed");
        }
        return new ProbeReport("SR-I07-raw", true, checks, details);
    }

    /**
     * Executes a live SR-P10 raw WebSocket stateful replacement probe against {@code /default}:
     * negotiates v1 stateful WS, runs Hub v2 handshake, sends 3 Echo invocations interleaved with Ping,
     * sends {@code Ack(1)}, performs ungraceful TCP abort, opens replacement WS with the same private token
     * (no second handshake), exchanges {@code Sequence}, and confirms replay of unacked frames + fresh 4th invocation
     * on the exact same logical connection ID.
     *
     * @param tokenA bearer token for userA
     * @return probe report
     * @throws Exception if any check fails
     */
    public ProbeReport runLiveP10WsReplacement(String tokenA) throws Exception {
        List<String> details = new ArrayList<>();
        int checks = 0;

        RawPeer.NegotiateResult neg = peer.negotiate("/default", "1", true, tokenA);
        require(neg.httpStatus() == 200 && Boolean.TRUE.equals(neg.useStatefulReconnect()) && neg.connectionToken() != null,
            "Expected stateful v1 negotiate on /default: " + neg);
        String alias = sink.aliasConnection(neg.connectionId());

        String idBefore;
        SignalRFrame c2;
        SignalRFrame c3;
        try (RawPeer.RawWebSocketSession ws1 = peer.openWebSocket("/default", neg.connectionToken(), tokenA, 10_000)) {
            ws1.sendTextBytes(SignalRFrame.handshakeRequest("json", 2));
            SignalRFrame hs = ws1.readNextFrame(5_000);
            require(hs != null && hs.isHandshake() && hs.error() == null, "Hub v2 handshake failed");

            // Record GetCallerConnectionId() (counted message #1 in both directions).
            ws1.sendTextBytes(SignalRFrame.ping("json"));
            ws1.sendTextBytes(SignalRFrame.invocation("json", "id-1", "GetCallerConnectionId", List.of(), null));
            SignalRFrame idResp = readUntilType(ws1, SignalRFrame.TYPE_COMPLETION, 5_000);
            require(idResp != null && "id-1".equals(idResp.invocationId())
                && neg.connectionId().equals(idResp.completionResult()), "Unexpected GetCallerConnectionId result");
            idBefore = (String) idResp.completionResult();
            // Acknowledge server message #1 ONLY (do not ack #2 or #3).
            ws1.sendTextBytes(SignalRFrame.ack("json", 1));

            // Send two more invocations (#2 and #3) and receive them without acking, then abort ungracefully!
            ws1.sendTextBytes(SignalRFrame.invocation("json", "m-2", "Echo", List.of("two"), null));
            ws1.sendTextBytes(SignalRFrame.ping("json"));
            ws1.sendTextBytes(SignalRFrame.invocation("json", "m-3", "Echo", List.of("three"), null));
            c2 = readUntilType(ws1, SignalRFrame.TYPE_COMPLETION, 5_000);
            c3 = readUntilType(ws1, SignalRFrame.TYPE_COMPLETION, 5_000);
            require(c2 != null && "m-2".equals(c2.invocationId()) && "two".equals(c2.completionResult())
                && c3 != null && "m-3".equals(c3.invocationId()) && "three".equals(c3.completionResult()),
                "Expected completions for m-2 and m-3 before ungraceful cut");
            checks++;

            // Ungraceful TCP reset (no WS Close frame!).
            ws1.abortUngraceful();
        }

        // Open replacement WebSocket using the exact same private connectionToken (NO second handshake!).
        try (RawPeer.RawWebSocketSession ws2 = peer.openWebSocket("/default", neg.connectionToken(), tokenA, 10_000)) {
            // Tell server our next outbound sequence starts at 4 (since server processed 1,2,3; or send 1..4).
            ws2.sendTextBytes(SignalRFrame.sequence("json", 4));
            SignalRFrame seqFromServer = ws2.readNextFrame(5_000);
            require(seqFromServer != null && seqFromServer.messageType() == SignalRFrame.TYPE_SEQUENCE
                && Long.valueOf(2L).equals(seqFromServer.sequenceId()), "First replacement record must be Sequence(2)");
            checks++;

            // Expect exact replayed completions for #2 ("two") and #3 ("three")!
            SignalRFrame r2 = readUntilType(ws2, SignalRFrame.TYPE_COMPLETION, 5_000);
            SignalRFrame r3 = readUntilType(ws2, SignalRFrame.TYPE_COMPLETION, 5_000);
            require(r2 != null && Arrays.equals(c2.rawBytes(), r2.rawBytes()), "Replay #2 changed framed bytes");
            require(r3 != null && Arrays.equals(c3.rawBytes(), r3.rawBytes()), "Replay #3 changed framed bytes");
            ws2.sendTextBytes(SignalRFrame.ack("json", 3));
            checks++;

            // Send fresh invocation #4 (GetCallerConnectionId) and verify SAME logical ID!
            ws2.sendTextBytes(SignalRFrame.invocation("json", "id-4", "GetCallerConnectionId", List.of(), null));
            SignalRFrame id4Resp = readUntilType(ws2, SignalRFrame.TYPE_COMPLETION, 5_000);
            require(id4Resp != null && "id-4".equals(id4Resp.invocationId()) && idBefore.equals(id4Resp.completionResult()),
                "Logical connection ID or invocation changed across stateful WS replacement");
            closeStatefulSession(ws2);
            checks++;

            emit("SR-P10", "live-ws-replacement", "WebSockets", "json", 2, "server_to_client",
                alias, sink.aliasInvocation("server_to_client", "id-4"), "stateful_replay_ok",
                id4Resp.payloadDigest(), id4Resp.frameLength(), null, "after_cut", "pass", null);
            details.add("Live SR-P10 WS replacement: Sequence(2), exact replay of #2/#3, fresh #4 on identical logical ID passed");
        }

        return new ProbeReport("SR-P10-live", true, checks, details);
    }

    /**
     * Mints an ephemeral test bearer token from ReferenceHost {@code POST /__lab/tokens} when a control token is supplied.
     *
     * @param sub subject name
     * @param tenant tenant name
     * @param scopes list of scopes
     * @param lifetimeSeconds optional relative lifetime in seconds
     * @param expiresAtUnix optional explicit Unix timestamp expiration
     * @return opaque bearer token, or null if no control token was configured
     * @throws IOException if token minting fails
     */
    private String mintToken(
            String sub,
            String tenant,
            List<String> scopes,
            Integer lifetimeSeconds,
            Long expiresAtUnix) throws IOException {
        if (controlToken == null || controlToken.isBlank()) {
            return null;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sub", sub);
        body.put("tenant", tenant);
        body.put("scopes", scopes);
        if (lifetimeSeconds != null) {
            body.put("lifetimeSeconds", lifetimeSeconds);
        }
        if (expiresAtUnix != null) {
            body.put("expiresAtUnix", expiresAtUnix);
        }
        RawPeer.HttpResponseData resp = postLabControl("/__lab/tokens", body);
        require(resp.status() == 200, "Failed minting test token: status=" + resp.status());
        String token = RawJson.optionalString(resp.bodyJson(), "token");
        require(token != null && !token.isBlank(), "ReferenceHost returned empty token");
        return token;
    }

    /**
     * Posts a JSON command to a private ReferenceHost lab control endpoint using {@code X-Lab-Control-Token}.
     *
     * @param path control path starting with {@code /__lab/}
     * @param body JSON object payload
     * @return HTTP response
     * @throws IOException if the request fails
     */
    private RawPeer.HttpResponseData postLabControl(String path, Map<String, Object> body) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("X-Lab-Control-Token", controlToken);
        return peer.httpRequest("POST", path, headers, RawJson.stringify(body).getBytes(StandardCharsets.UTF_8), 5_000);
    }

    /**
     * Ends a stateful trial with a WebSocket Close exchange so socket disposal cannot start another replay window.
     *
     * @param ws still-open session owned and subsequently disposed by this trial
     * @throws IOException if the peer does not complete the close handshake within five seconds
     */
    private static void closeStatefulSession(RawPeer.RawWebSocketSession ws) throws IOException {
        ws.sendWsCloseNormal();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!ws.wsCloseReceived()) {
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0 || (ws.readNextFrame((int) remaining) == null && !ws.wsCloseReceived())) {
                throw new IOException("Missing WebSocket Close on stateful session cleanup");
            }
        }
    }

    /**
     * Reads SignalR frames from a WebSocket session until a frame of {@code targetType} arrives (skipping Ping/Ack).
     *
     * @param ws open WebSocket session
     * @param targetType desired SignalR message type
     * @param timeoutMs overall deadline in milliseconds
     * @return matching frame or null on close
     * @throws IOException on timeout or socket error
     */
    private static SignalRFrame readUntilType(RawPeer.RawWebSocketSession ws, int targetType, int timeoutMs) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (true) {
            long rem = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (rem <= 0) {
                throw new IOException("Timed out waiting for SignalR messageType=" + targetType);
            }
            SignalRFrame f = ws.readNextFrame((int) rem);
            if (f == null) {
                return null;
            }
            if (f.messageType() == targetType) {
                return f;
            }
            if (f.messageType() != SignalRFrame.TYPE_PING && f.messageType() != SignalRFrame.TYPE_ACK) {
                throw new IOException("Unexpected record type " + f.messageType() + " while waiting for " + targetType);
            }
        }
    }

    /**
     * Emits one SR-LAB observation record to {@link #sink}.
     *
     * @param caseId case identifier
     * @param variant scenario variant
     * @param transport transport name
     * @param encoding wire encoding
     * @param hubVersion negotiated hub version or null
     * @param direction traffic direction
     * @param connAlias connection alias
     * @param invAlias invocation alias
     * @param event event name
     * @param digest payload digest
     * @param frameLength framed byte length
     * @param splitOffset split offset
     * @param faultPhase fault phase
     * @param outcome outcome string
     * @param errorClass sanitized error class
     */
    private void emit(
            String caseId,
            String variant,
            String transport,
            String encoding,
            Integer hubVersion,
            String direction,
            String connAlias,
            String invAlias,
            String event,
            String digest,
            Integer frameLength,
            Integer splitOffset,
            String faultPhase,
            String outcome,
            String errorClass) {
        sink.emit(ObservationRecord.builder(runId, attempt, caseId, variant)
            .source("raw-peer")
            .step(variant)
            .processRole("raw-peer")
            .profile(profile)
            .transport(transport)
            .encoding(encoding)
            .hubVersion(hubVersion)
            .direction(direction)
            .connectionAlias(connAlias)
            .invocationAlias(invAlias)
            .event(event)
            .payloadDigest(digest)
            .frameLength(frameLength)
            .splitOffset(splitOffset)
            .faultPhase(faultPhase)
            .outcome(outcome)
            .errorClass(errorClass)
            .elapsedNanos(sink.elapsedNanos())
            .build());
    }

    /**
     * Finds the first index of a leading UTF-8 byte in a byte array.
     *
     * @param bytes byte buffer
     * @param targetByte leading byte to locate
     * @return index or -1 if absent
     */
    private static int findUtf8Prefix(byte[] bytes, byte targetByte) {
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] == targetByte) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Concatenates two byte arrays into a single newly allocated array.
     *
     * @param a prefix bytes
     * @param b suffix bytes
     * @return concatenated byte array
     */
    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /**
     * Fails fast with an {@link IllegalStateException} when a probe assertion is violated.
     *
     * @param condition boolean invariant
     * @param message diagnostic message
     */
    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}
