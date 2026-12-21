package io.github.izuloom.korda.signalr.spring;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubAudience;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubConnection;
import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.HubLifecycle;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.SignalRServer;
import io.github.izuloom.korda.signalr.spring.internal.SignalRRuntime;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/**
 * Real embedded Tomcat 11.0.27 raw TCP socket integration tests covering SPR-02, SPR-05, SR-S02, and SR-P08:
 * WebSocket upgrade refusals, {@code h2c}, split UTF-16 surrogates, MessagePack binary fragmentation,
 * 65,536/65,537 POST limits, 10-second stalled chunked POST 408, SSE, Long Polling, HTTP-11 final drain,
 * stateful reconnect v2, missing {@code ServerContainer}, and non-root {@code /app} context path.
 */
final class TomcatNetworkAndUpgradeTest {

    private static final String RS = "\u001e";

    /**
     * Fills the bounded I/O pool before the opening SSE flush. Tomcat must discard the buffered comment,
     * send an empty 503, then accept a new negotiation once capacity returns.
     *
     * @throws Exception if socket I/O or pool coordination fails
     */
    @Test
    void rejectedOpeningSseFlushReturnsEmpty503AndRecovers() throws Exception {
        try (var host = TomcatTestSupport.startHost("", true, false, Map.of(), FullHubMvcConfig.class)) {
            var negotiation = post(host, "/chat/negotiate?negotiateVersion=1", "alice", new byte[0]);
            String token = TomcatTestSupport.extractJsonString(negotiation.bodyText(), "connectionToken");
            assertNotNull(token);
            var io = host.context.getBean(SignalRRuntime.class).ioExecutor();
            var occupied = new CountDownLatch(SignalRRuntime.IO_THREADS);
            var release = new CountDownLatch(1);
            var drained = new CountDownLatch(SignalRRuntime.IO_QUEUE_CAPACITY);
            try {
                for (int i = 0; i < SignalRRuntime.IO_THREADS; i++) {
                    io.execute(() -> {
                        occupied.countDown();
                        try {
                            release.await();
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    });
                }
                assertTrue(occupied.await(5, TimeUnit.SECONDS));
                for (int i = 0; i < SignalRRuntime.IO_QUEUE_CAPACITY; i++) {
                    io.execute(drained::countDown);
                }
                try (Socket socket = host.openHttpSocket(5_000)) {
                    String request = "GET /chat?id=" + token + " HTTP/1.1\r\nHost: localhost\r\nX-User: alice\r\n"
                            + "Accept: text/event-stream\r\nConnection: close\r\n\r\n";
                    var response = TomcatTestSupport.sendRawHttp(socket, request, new byte[0]);
                    assertEquals(503, response.status());
                    assertEquals("0", response.firstHeader("content-length"));
                    assertEquals(0, response.body().length);
                }
            } finally {
                release.countDown();
            }
            assertTrue(drained.await(5, TimeUnit.SECONDS));
            assertEquals(200, post(host, "/chat/negotiate", "alice", new byte[0]).status());
        }
    }

    /**
     * Exercises SPR-05 raw HTTP/1.1 WebSocket upgrade refusals (400 malformed markers / simultaneous SSE+WS,
     * 403 changed owner exact 49-byte body, 404 unknown token exact 26-byte body, 409 duplicate attach empty body,
     * standalone {@code Upgrade: h2c} staying ordinary HTTP), verifying a subsequent valid 101 WS + Echo succeeds.
     *
     * @throws Exception if socket I/O fails
     */
    @Test
    void rawTcpWebSocketUpgradeRefusalsH2cAndSubsequentValidUpgrade() throws Exception {
        try (TomcatTestSupport.RunningHost host = TomcatTestSupport.startHost(
                "", true, false, Map.of(), FullHubMvcConfig.class)) {
            // Negotiate v1 as alice
            TomcatTestSupport.RawHttpResponse neg = post(host, "/chat/negotiate?negotiateVersion=1", "alice", new byte[0]);
            assertEquals(200, neg.status());
            String token = TomcatTestSupport.extractJsonString(neg.bodyText(), "connectionToken");
            assertNotNull(token);

            // 1. Malformed WS markers -> exact 400 empty body (never creates poll!)
            String validKey = TomcatTestSupport.randomWebSocketKey();
            List<String> malformedWsRequests = List.of(
                    // Missing Connection: Upgrade
                    "GET /chat?id=" + token + " HTTP/1.1\r\nHost: localhost\r\nX-User: alice\r\n"
                            + "Upgrade: websocket\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: " + validKey + "\r\n\r\n",
                    // Wrong Sec-WebSocket-Version: 12
                    "GET /chat?id=" + token + " HTTP/1.1\r\nHost: localhost\r\nX-User: alice\r\n"
                            + "Connection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 12\r\n"
                            + "Sec-WebSocket-Key: " + validKey + "\r\n\r\n",
                    // Duplicate Sec-WebSocket-Version
                    "GET /chat?id=" + token + " HTTP/1.1\r\nHost: localhost\r\nX-User: alice\r\n"
                            + "Connection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\n"
                            + "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: " + validKey + "\r\n\r\n",
                    // Invalid Sec-WebSocket-Key (not 16 bytes base64)
                    "GET /chat?id=" + token + " HTTP/1.1\r\nHost: localhost\r\nX-User: alice\r\n"
                            + "Connection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\n"
                            + "Sec-WebSocket-Key: not-a-valid-key\r\n\r\n",
                    // Sec-WebSocket-Key without Upgrade: websocket
                    "GET /chat?id=" + token + " HTTP/1.1\r\nHost: localhost\r\nX-User: alice\r\n"
                            + "Sec-WebSocket-Key: " + validKey + "\r\n\r\n",
                    // Non-empty body framing on WS upgrade
                    "GET /chat?id=" + token + " HTTP/1.1\r\nHost: localhost\r\nX-User: alice\r\n"
                            + "Connection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\n"
                            + "Sec-WebSocket-Key: " + validKey + "\r\nContent-Length: 4\r\n\r\n",
                    // Simultaneous Accept: text/event-stream and Upgrade: websocket -> 400
                    "GET /chat?id=" + token + " HTTP/1.1\r\nHost: localhost\r\nX-User: alice\r\n"
                            + "Accept: text/event-stream\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n"
                            + "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: " + validKey + "\r\n\r\n");

            for (String rawReq : malformedWsRequests) {
                try (Socket s = host.openHttpSocket(5_000)) {
                    byte[] body = rawReq.contains("Content-Length: 4") ? "1234".getBytes(StandardCharsets.US_ASCII) : new byte[0];
                    TomcatTestSupport.RawHttpResponse resp = TomcatTestSupport.sendRawHttp(s, rawReq, body);
                    assertEquals(400, resp.status(), "Expected 400 for malformed WS request");
                    assertEquals(0, resp.body().length, "Expected empty 400 body");
                }
            }

            // 2. Changed authenticated owner -> 403 exact 49-byte UTF-8 body (no trailing newline)
            try (Socket s = host.openHttpSocket(5_000)) {
                TomcatTestSupport.RawHttpResponse resp = TomcatTestSupport.sendRawHttp(
                        s, wsUpgradeHeaders("/chat?id=" + token, "bob"), new byte[0]);
                assertEquals(403, resp.status());
                assertEquals("The user associated with this connection changed.", resp.bodyText());
                assertEquals(49, resp.body().length);
            }

            // 3. Unknown private token -> 404 exact 26-byte UTF-8 body (no trailing newline)
            try (Socket s = host.openHttpSocket(5_000)) {
                TomcatTestSupport.RawHttpResponse resp = TomcatTestSupport.sendRawHttp(
                        s, wsUpgradeHeaders("/chat?id=unknownToken1234567890", "alice"), new byte[0]);
                assertEquals(404, resp.status());
                assertEquals("No Connection with that ID", resp.bodyText());
                assertEquals(26, resp.body().length);
            }

            // 4. Standalone Upgrade: h2c stays ordinary HTTP (negotiate a fresh LP token and confirm h2c activates LP 200!)
            TomcatTestSupport.RawHttpResponse lpNeg = post(host, "/chat/negotiate?negotiateVersion=1", "alice", new byte[0]);
            String lpToken = TomcatTestSupport.extractJsonString(lpNeg.bodyText(), "connectionToken");
            try (Socket s = host.openHttpSocket(5_000)) {
                String h2cReq = "GET /chat?id=" + lpToken + " HTTP/1.1\r\nHost: localhost\r\nX-User: alice\r\n"
                        + "Connection: Upgrade, HTTP2-Settings\r\nUpgrade: h2c\r\nHTTP2-Settings: AAMAAABkAAQAoAAAAAIAAAAA\r\n\r\n";
                TomcatTestSupport.RawHttpResponse resp = TomcatTestSupport.sendRawHttp(s, h2cReq, new byte[0]);
                assertEquals(200, resp.status());
                assertEquals("application/octet-stream", resp.firstHeader("content-type"));
                assertEquals("0", resp.firstHeader("content-length"));
            }

            // 5. Valid synchronous 101 WS upgrade on original token still succeeds; duplicate ordinary attach returns 409 empty
            try (Socket ws = host.openHttpSocket(5_000)) {
                OutputStream out = ws.getOutputStream();
                out.write(wsUpgradeHeaders("/chat?id=" + token, "alice", "Sec-WebSocket-Extensions: permessage-deflate\r\n"
                        + "Sec-WebSocket-Protocol: custom-proto\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                BufferedInputStream in = new BufferedInputStream(ws.getInputStream());
                TomcatTestSupport.RawHttpResponse upgradeResp = TomcatTestSupport.readHttpResponse(in, false);
                assertEquals(101, upgradeResp.status());
                // Must negotiate zero extensions (no compression) and zero subprotocols
                assertNull(upgradeResp.firstHeader("sec-websocket-extensions"));
                assertNull(upgradeResp.firstHeader("sec-websocket-protocol"));

                // Duplicate ordinary WS attach on same token -> 409 empty body
                try (Socket dup = host.openHttpSocket(5_000)) {
                    TomcatTestSupport.RawHttpResponse dupResp = TomcatTestSupport.sendRawHttp(
                            dup, wsUpgradeHeaders("/chat?id=" + token, "alice"), new byte[0]);
                    assertEquals(409, dupResp.status());
                    assertEquals(0, dupResp.body().length);
                }

                // Split handshake + coalesced Echo invocation across fragments including split UTF-16 surrogate (😀)
                String hsAndEcho = "{\"protocol\":\"json\",\"version\":1}" + RS
                        + "{\"type\":1,\"invocationId\":\"1\",\"target\":\"Echo\",\"arguments\":[\"hi \uD83D\uDE00\"]}" + RS;
                byte[] utf8 = hsAndEcho.getBytes(StandardCharsets.UTF_8);
                // Split right in the middle of the 4-byte UTF-8 sequence for U+1F600 (F0 9F | 98 80)
                int splitIdx = hsAndEcho.indexOf("\uD83D\uDE00") + 2;
                byte[] part1 = new byte[splitIdx];
                byte[] part2 = new byte[utf8.length - splitIdx];
                System.arraycopy(utf8, 0, part1, 0, splitIdx);
                System.arraycopy(utf8, splitIdx, part2, 0, part2.length);
                TomcatTestSupport.writeWsClientFrame(out, false, 1, part1);
                TomcatTestSupport.writeWsClientFrame(out, true, 0, part2);

                String hsResp = readUntilRs(in);
                assertEquals("{}" + RS, hsResp);
                String echoResp = readUntilRs(in);
                assertTrue(echoResp.contains("\"type\":3"));
                assertTrue(echoResp.contains("\"invocationId\":\"1\""));
                assertTrue(echoResp.contains("hi \uD83D\uDE00"));

                // Verify server-side group broadcast via injected SignalRServer delivers on the live socket
                SignalRServer server = host.context.getBean("signalRServer", SignalRServer.class);
                FullHubMvcConfig.HubState state = host.context.getBean(FullHubMvcConfig.HubState.class);
                assertTrue(state.connectedLatch.await(5, TimeUnit.SECONDS));
                String connId = state.lastConnectionId.get();
                server.groups("/chat").add(connId, "room1").toCompletableFuture().get(5, TimeUnit.SECONDS);
                server.clients("/chat")
                        .send(new HubAudience(HubAudience.Kind.GROUPS, Set.of("room1"), Set.of()),
                                "Notice",
                                List.of(new HubValue.Text("broadcast-ok")))
                        .toCompletableFuture()
                        .get(5, TimeUnit.SECONDS);
                String notice = readUntilRs(in);
                assertTrue(notice.contains("\"target\":\"Notice\""));
                assertTrue(notice.contains("broadcast-ok"));
            }
        }
    }

    /**
     * Exercises direct WebSocket with MessagePack binary fragmentation, stateful reconnect v2 abrupt TCP drop and
     * replacement with {@code Sequence} and replay, SSE JSON + binary MessagePack SSE refusal, and Long Polling
     * (initial empty 200, MessagePack binary batch, overlap 204 without Content-Length, DELETE 202, and HTTP-11
     * final unread drain).
     *
     * @throws Exception if network I/O fails
     */
    @Test
    void transportsJsonMsgPackSseLpHttp11AndStatefulV2Resume() throws Exception {
        try (TomcatTestSupport.RunningHost host = TomcatTestSupport.startHost(
                "", true, false, Map.of(), FullHubMvcConfig.class)) {
            // 1. Direct WebSocket with MessagePack binary fragmentation
            try (Socket ws = host.openHttpSocket(5_000)) {
                OutputStream out = ws.getOutputStream();
                out.write(wsUpgradeHeaders("/chat", "alice").getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                BufferedInputStream in = new BufferedInputStream(ws.getInputStream());
                assertEquals(101, TomcatTestSupport.readHttpResponse(in, false).status());

                byte[] mpHandshake = ("{\"protocol\":\"messagepack\",\"version\":1}" + RS).getBytes(StandardCharsets.UTF_8);
                // Send handshake in binary frame split in two
                TomcatTestSupport.writeWsClientFrame(out, false, 2, java.util.Arrays.copyOfRange(mpHandshake, 0, 12));
                TomcatTestSupport.writeWsClientFrame(out, true, 0, java.util.Arrays.copyOfRange(mpHandshake, 12, mpHandshake.length));

                TomcatTestSupport.WsFrame hsReply = TomcatTestSupport.readWsServerFrame(in);
                assertArrayEquals("{}\u001e".getBytes(StandardCharsets.UTF_8), hsReply.payload());

                // MessagePack Invocation: [1, {}, "1", "Echo", ["mp"]] -> 95 01 80 a1 31 a4 45 63 68 6f 91 a2 6d 70 (14 bytes = 0x0e)
                byte[] mpInvoke = new byte[] {
                    0x0e, (byte) 0x95, 0x01, (byte) 0x80, (byte) 0xa1, '1',
                    (byte) 0xa4, 'E', 'c', 'h', 'o', (byte) 0x91, (byte) 0xa2, 'm', 'p'
                };
                // Fragment right after length prefix byte!
                TomcatTestSupport.writeWsClientFrame(out, false, 2, new byte[] {mpInvoke[0]});
                TomcatTestSupport.writeWsClientFrame(out, true, 0, java.util.Arrays.copyOfRange(mpInvoke, 1, mpInvoke.length));

                TomcatTestSupport.WsFrame mpReply = TomcatTestSupport.readWsServerFrame(in);
                assertEquals(2, mpReply.opcode(), "MessagePack reply must use binary WS frame");
                // Completion [3, {}, "1", 3, "mp"] contains "mp"
                assertTrue(new String(mpReply.payload(), StandardCharsets.ISO_8859_1).contains("mp"));
            }

            // 2. SSE JSON: headers, immediate :\r\n comment, POST handshake + Echo, and SSE event formatting
            TomcatTestSupport.RawHttpResponse sseNeg = post(host, "/chat/negotiate?negotiateVersion=1", "alice", new byte[0]);
            String sseToken = TomcatTestSupport.extractJsonString(sseNeg.bodyText(), "connectionToken");
            try (Socket sse = host.openHttpSocket(5_000)) {
                OutputStream out = sse.getOutputStream();
                String sseReq = "GET /chat?id=" + sseToken + " HTTP/1.1\r\nHost: localhost\r\nX-User: alice\r\n"
                        + "Accept: text/event-stream\r\n\r\n";
                out.write(sseReq.getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                BufferedInputStream in = new BufferedInputStream(sse.getInputStream());
                TomcatTestSupport.RawHttpResponse sseHeaders = TomcatTestSupport.readHttpResponse(in, false);
                assertEquals(200, sseHeaders.status());
                assertEquals("text/event-stream", sseHeaders.firstHeader("content-type"));
                assertEquals("no-cache,no-store", sseHeaders.firstHeader("cache-control"));
                assertEquals("no-cache", sseHeaders.firstHeader("pragma"));
                assertEquals("identity", sseHeaders.firstHeader("content-encoding"));

                // Read opening :\r\n comment (may be chunked on HTTP/1.1)
                String opening = readNextSseChunk(in, sseHeaders);
                assertEquals(":\r\n", opening);

                // POST handshake + Echo over HTTP POST
                String body = "{\"protocol\":\"json\",\"version\":1}" + RS
                        + "{\"type\":1,\"invocationId\":\"s1\",\"target\":\"Echo\",\"arguments\":[\"sse-ok\"]}" + RS;
                TomcatTestSupport.RawHttpResponse postResp = post(
                        host, "/chat?id=" + sseToken, "alice", body.getBytes(StandardCharsets.UTF_8));
                assertEquals(200, postResp.status());

                StringBuilder sseEvents = new StringBuilder();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!sseEvents.toString().contains("sse-ok") && System.nanoTime() < deadline) {
                    sseEvents.append(readNextSseChunk(in, sseHeaders));
                }
                assertTrue(sseEvents.toString().contains("data: {}" + RS + "\r\n\r\n"));
                assertTrue(sseEvents.toString().contains("sse-ok"));
            }

            // 3. Binary SSE (MessagePack) refusal -> text handshake error + EOF
            TomcatTestSupport.RawHttpResponse sseMpNeg = post(host, "/chat/negotiate?negotiateVersion=1", "alice", new byte[0]);
            String sseMpToken = TomcatTestSupport.extractJsonString(sseMpNeg.bodyText(), "connectionToken");
            try (Socket sseMp = host.openHttpSocket(5_000)) {
                OutputStream out = sseMp.getOutputStream();
                out.write(("GET /chat?id=" + sseMpToken + " HTTP/1.1\r\nHost: localhost\r\nX-User: alice\r\n"
                        + "Accept: text/event-stream\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                BufferedInputStream in = new BufferedInputStream(sseMp.getInputStream());
                TomcatTestSupport.RawHttpResponse hdrs = TomcatTestSupport.readHttpResponse(in, false);
                assertEquals(200, hdrs.status());
                assertEquals(":\r\n", readNextSseChunk(in, hdrs));

                TomcatTestSupport.RawHttpResponse mpPost = post(
                        host,
                        "/chat?id=" + sseMpToken,
                        "alice",
                        ("{\"protocol\":\"messagepack\",\"version\":1}" + RS).getBytes(StandardCharsets.UTF_8));
                assertEquals(200, mpPost.status());

                String errChunk = readNextSseChunk(in, hdrs);
                assertTrue(errChunk.contains("data: {\"error\":"));
                assertTrue(errChunk.contains(RS + "\r\n\r\n"));
            }

            // 4. Long Polling: initial empty 200, handshake + Echo, overlap 204 without Content-Length, DELETE 202
            TomcatTestSupport.RawHttpResponse lpNeg = post(host, "/chat/negotiate?negotiateVersion=1", "alice", new byte[0]);
            String lpToken = TomcatTestSupport.extractJsonString(lpNeg.bodyText(), "connectionToken");
            TomcatTestSupport.RawHttpResponse initialPoll = get(host, "/chat?id=" + lpToken, "alice");
            assertEquals(200, initialPoll.status());
            assertEquals("application/octet-stream", initialPoll.firstHeader("content-type"));
            assertEquals("0", initialPoll.firstHeader("content-length"));
            assertEquals("no-cache, no-store", initialPoll.firstHeader("cache-control"));

            String lpBody = "{\"protocol\":\"json\",\"version\":1}" + RS
                    + "{\"type\":1,\"invocationId\":\"lp1\",\"target\":\"Echo\",\"arguments\":[\"lp-ok\"]}" + RS;
            assertEquals(200, post(host, "/chat?id=" + lpToken, "alice", lpBody.getBytes(StandardCharsets.UTF_8)).status());

            StringBuilder lpOut = new StringBuilder();
            for (int i = 0; i < 3 && !lpOut.toString().contains("lp-ok"); i++) {
                TomcatTestSupport.RawHttpResponse poll = get(host, "/chat?id=" + lpToken, "alice");
                assertEquals(200, poll.status());
                lpOut.append(poll.bodyText());
            }
            assertTrue(lpOut.toString().contains("{}" + RS));
            assertTrue(lpOut.toString().contains("lp-ok"));

            // Overlap poll: hold poll 1, issue poll 2 -> poll 1 returns 204 with NO body and NO Content-Length; DELETE -> 202 and poll 2 returns 204
            CompletableFuture<TomcatTestSupport.RawHttpResponse> poll1 = CompletableFuture.supplyAsync(() -> {
                try {
                    return get(host, "/chat?id=" + lpToken, "alice");
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            Thread.sleep(150);
            CompletableFuture<TomcatTestSupport.RawHttpResponse> poll2 = CompletableFuture.supplyAsync(() -> {
                try {
                    return get(host, "/chat?id=" + lpToken, "alice");
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            TomcatTestSupport.RawHttpResponse poll1Resp = poll1.get(5, TimeUnit.SECONDS);
            assertEquals(204, poll1Resp.status());
            assertEquals(0, poll1Resp.body().length);
            assertNull(poll1Resp.firstHeader("content-length"));

            Thread.sleep(100);
            TomcatTestSupport.RawHttpResponse delResp = delete(host, "/chat?id=" + lpToken, "alice");
            assertEquals(202, delResp.status());
            TomcatTestSupport.RawHttpResponse poll2Resp = poll2.get(5, TimeUnit.SECONDS);
            assertEquals(204, poll2Resp.status());
            assertNull(poll2Resp.firstHeader("content-length"));

            // 5. HTTP-11 final LP drain on bad handshake (no pending GET) -> single winner 200, second GET 404
            TomcatTestSupport.RawHttpResponse drainNeg = post(host, "/chat/negotiate?negotiateVersion=1", "alice", new byte[0]);
            String drainToken = TomcatTestSupport.extractJsonString(drainNeg.bodyText(), "connectionToken");
            assertEquals(200, get(host, "/chat?id=" + drainToken, "alice").status());
            assertEquals(200, post(
                    host,
                    "/chat?id=" + drainToken,
                    "alice",
                    ("{\"protocol\":\"json\",\"version\":3}" + RS).getBytes(StandardCharsets.UTF_8)).status());
            TomcatTestSupport.RawHttpResponse finalRead = get(host, "/chat?id=" + drainToken, "alice");
            assertEquals(200, finalRead.status());
            assertEquals("application/octet-stream", finalRead.firstHeader("content-type"));
            assertTrue(finalRead.bodyText().contains("\"error\""));
            assertEquals(404, get(host, "/chat?id=" + drainToken, "alice").status());

            // 6. Stateful reconnect v2 over real Tomcat TCP: abrupt TCP close (no WS Close frame) -> reconnect receives Sequence + replay
            TomcatTestSupport.RawHttpResponse srNeg = post(
                    host, "/stateful/negotiate?negotiateVersion=1&useStatefulReconnect=true", "alice", new byte[0]);
            assertEquals(200, srNeg.status());
            assertTrue(srNeg.bodyText().contains("\"useStatefulReconnect\":true"));
            String srToken = TomcatTestSupport.extractJsonString(srNeg.bodyText(), "connectionToken");
            String srConnId = TomcatTestSupport.extractJsonString(srNeg.bodyText(), "connectionId");
            FullHubMvcConfig.HubState state = host.context.getBean(FullHubMvcConfig.HubState.class);
            int connectsBefore = state.statefulConnectCount.get();

            Socket ws1 = host.openHttpSocket(5_000);
            try {
                OutputStream out1 = ws1.getOutputStream();
                out1.write(wsUpgradeHeaders("/stateful?id=" + srToken, "alice").getBytes(StandardCharsets.ISO_8859_1));
                out1.flush();
                BufferedInputStream in1 = new BufferedInputStream(ws1.getInputStream());
                assertEquals(101, TomcatTestSupport.readHttpResponse(in1, false).status());

                // Hub v2 handshake
                TomcatTestSupport.writeWsClientFrame(
                        out1, true, 1, ("{\"protocol\":\"json\",\"version\":2}" + RS).getBytes(StandardCharsets.UTF_8));
                assertEquals("{}" + RS, readUntilRs(in1));

                // Invoke Echo so message #1 is issued, then abruptly close TCP without WS Close frame and without Ack!
                TomcatTestSupport.writeWsClientFrame(
                        out1,
                        true,
                        1,
                        ("{\"type\":1,\"invocationId\":\"r1\",\"target\":\"Echo\",\"arguments\":[\"before-cut\"]}" + RS)
                                .getBytes(StandardCharsets.UTF_8));
                String reply1 = readUntilRs(in1);
                assertTrue(reply1.contains("before-cut"));
                // Abrupt TCP drop (SO_LINGER=0 sends RST without WS Close frame)
                ws1.setSoLinger(true, 0);
            } finally {
                ws1.close();
            }

            // Reconnect on same private token -> receive Sequence(1) + replayed unacked message #1, same logical ID & 1 lifecycle!
            try (Socket ws2 = host.openHttpSocket(5_000)) {
                OutputStream out2 = ws2.getOutputStream();
                out2.write(wsUpgradeHeaders("/stateful?id=" + srToken, "alice").getBytes(StandardCharsets.ISO_8859_1));
                out2.flush();
                BufferedInputStream in2 = new BufferedInputStream(ws2.getInputStream());
                assertEquals(101, TomcatTestSupport.readHttpResponse(in2, false).status());

                // Send client Sequence(2) concurrently
                TomcatTestSupport.writeWsClientFrame(
                        out2, true, 1, ("{\"type\":9,\"sequenceId\":2}" + RS).getBytes(StandardCharsets.UTF_8));

                StringBuilder resumed = new StringBuilder();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while ((!resumed.toString().contains("\"type\":9") || !resumed.toString().contains("before-cut"))
                        && System.nanoTime() < deadline) {
                    resumed.append(readUntilRs(in2));
                }
                assertTrue(resumed.toString().contains("\"type\":9"), "Expected Sequence frame on resume");
                assertTrue(resumed.toString().contains("before-cut"), "Expected unacked message replay on resume");
                assertEquals(connectsBefore + 1, state.statefulConnectCount.get(), "Must not restart lifecycle on resume");
                assertEquals(srConnId, state.lastStatefulConnectionId.get());
            }
        }
    }

    /**
     * Exercises real Tomcat 65,536 vs 65,537 fixed and chunked POST body limits (200 vs 413 with zero admitted bytes)
     * and the real 10-second stalled chunked POST timeout (408 empty body) followed by a valid successor POST on the
     * same logical connection.
     *
     * @throws Exception if network I/O fails
     */
    @Test
    void realTomcatPostBodyLimits65536Vs65537And10SecondStalledChunked408() throws Exception {
        try (TomcatTestSupport.RunningHost host = TomcatTestSupport.startHost(
                "", true, false, Map.of(), FullHubMvcConfig.class)) {
            FullHubMvcConfig.HubState state = host.context.getBean(FullHubMvcConfig.HubState.class);

            // Establish LP session and complete handshake
            TomcatTestSupport.RawHttpResponse neg = post(host, "/chat/negotiate?negotiateVersion=1", "alice", new byte[0]);
            String token = TomcatTestSupport.extractJsonString(neg.bodyText(), "connectionToken");
            assertEquals(200, get(host, "/chat?id=" + token, "alice").status());
            assertEquals(200, post(
                    host,
                    "/chat?id=" + token,
                    "alice",
                    ("{\"protocol\":\"json\",\"version\":1}" + RS).getBytes(StandardCharsets.UTF_8)).status());
            assertEquals("{}" + RS, get(host, "/chat?id=" + token, "alice").bodyText());

            // 1. Exact 65,536-byte fixed POST of legal Ping frames (11 bytes each + padded legal invocations) -> 200
            byte[] exact65536 = buildLegalBatchOfExactLength(65_536);
            assertEquals(65_536, exact65536.length);
            TomcatTestSupport.RawHttpResponse okFixed = post(host, "/chat?id=" + token, "alice", exact65536);
            assertEquals(200, okFixed.status());

            // 2. Fixed 65,537-byte POST -> 413 empty body, zero admitted bytes (Counted("over-fixed") never invoked!)
            byte[] over65537 = buildOverLimitBatchWithCounted(65_537, "over-fixed");
            assertEquals(65_537, over65537.length);
            TomcatTestSupport.RawHttpResponse tooLargeFixed = post(host, "/chat?id=" + token, "alice", over65537);
            assertEquals(413, tooLargeFixed.status());
            assertEquals(0, tooLargeFixed.body().length);
            assertFalse(state.countedCalls.contains("over-fixed"));

            // 3. Chunked 65,536-byte POST -> 200
            TomcatTestSupport.RawHttpResponse okChunked = postChunked(host, "/chat?id=" + token, "alice", exact65536);
            assertEquals(200, okChunked.status());

            // 4. Chunked 65,537-byte POST -> 413 empty body, zero admitted bytes
            byte[] overChunked = buildOverLimitBatchWithCounted(65_537, "over-chunked");
            TomcatTestSupport.RawHttpResponse tooLargeChunked = postChunked(host, "/chat?id=" + token, "alice", overChunked);
            assertEquals(413, tooLargeChunked.status());
            assertEquals(0, tooLargeChunked.body().length);
            assertFalse(state.countedCalls.contains("over-chunked"));

            // 5. Real 10-second stalled chunked POST -> empty 408, zero admitted bytes, successor Counted("fresh") succeeds!
            String latePayload = "{\"type\":1,\"invocationId\":\"late1\",\"target\":\"Counted\",\"arguments\":[\"late\"]}" + RS;
            byte[] firstHalf = latePayload.substring(0, 20).getBytes(StandardCharsets.UTF_8);

            try (Socket stalled = host.openHttpSocket(15_000)) {
                OutputStream out = stalled.getOutputStream();
                String headers = "POST /chat?id=" + token + " HTTP/1.1\r\nHost: localhost\r\nX-User: alice\r\n"
                        + "Transfer-Encoding: chunked\r\n\r\n";
                out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
                out.write((Integer.toHexString(firstHalf.length) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.write(firstHalf);
                out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();

                // Queue valid successor POST while first POST is stalled
                CompletableFuture<TomcatTestSupport.RawHttpResponse> successor = CompletableFuture.supplyAsync(() -> {
                    try {
                        Thread.sleep(300);
                        String fresh = "{\"type\":1,\"invocationId\":\"fresh1\",\"target\":\"Counted\",\"arguments\":[\"fresh\"]}" + RS;
                        return post(host, "/chat?id=" + token, "alice", fresh.getBytes(StandardCharsets.UTF_8));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });

                BufferedInputStream in = new BufferedInputStream(stalled.getInputStream());
                TomcatTestSupport.RawHttpResponse timeoutResp = TomcatTestSupport.readHttpResponse(in, true);
                assertEquals(408, timeoutResp.status());
                assertEquals(0, timeoutResp.body().length);

                TomcatTestSupport.RawHttpResponse freshResp = successor.get(5, TimeUnit.SECONDS);
                assertEquals(200, freshResp.status());
            }

            // Drain LP response and assert only "fresh" ran (zero "late")
            TomcatTestSupport.RawHttpResponse pollResult = get(host, "/chat?id=" + token, "alice");
            assertEquals(200, pollResult.status());
            assertTrue(pollResult.bodyText().contains("\"invocationId\":\"fresh1\""));
            assertTrue(state.countedCalls.contains("fresh"));
            assertFalse(state.countedCalls.contains("late"));
        }
    }

    /**
     * Verifies missing {@code ServerContainer} attribute starts HTTP cleanly, omits WebSockets in negotiate,
     * refuses explicit WS upgrades with 404 {@code "WebSockets transport not supported by this end point type"},
     * and serves Long Polling cleanly; also verifies non-root context path {@code /app}.
     *
     * @throws Exception if network I/O fails
     */
    @Test
    void missingServerContainerOmitsWsAndNonRootContextPathWorks() throws Exception {
        // 1. Missing ServerContainer (enableWebSocket = false)
        try (TomcatTestSupport.RunningHost noWs = TomcatTestSupport.startHost(
                "", false, false, Map.of(), FullHubMvcConfig.class)) {
            TomcatTestSupport.RawHttpResponse neg = post(noWs, "/chat/negotiate?negotiateVersion=1", "alice", new byte[0]);
            assertEquals(200, neg.status());
            assertFalse(neg.bodyText().contains("WebSockets"));
            assertTrue(neg.bodyText().contains("ServerSentEvents"));
            assertTrue(neg.bodyText().contains("LongPolling"));
            String token = TomcatTestSupport.extractJsonString(neg.bodyText(), "connectionToken");

            try (Socket s = noWs.openHttpSocket(5_000)) {
                TomcatTestSupport.RawHttpResponse wsRefusal = TomcatTestSupport.sendRawHttp(
                        s, wsUpgradeHeaders("/chat?id=" + token, "alice"), new byte[0]);
                assertEquals(404, wsRefusal.status());
                assertEquals("WebSockets transport not supported by this end point type", wsRefusal.bodyText());
            }

            // LP still works on the same token!
            assertEquals(200, get(noWs, "/chat?id=" + token, "alice").status());
        }

        // 2. Non-root context path /app
        try (TomcatTestSupport.RunningHost appCtx = TomcatTestSupport.startHost(
                "/app", true, false, Map.of(), FullHubMvcConfig.class)) {
            TomcatTestSupport.RawHttpResponse neg = post(appCtx, "/app/chat/negotiate?negotiateVersion=1", "alice", new byte[0]);
            assertEquals(200, neg.status());
            String token = TomcatTestSupport.extractJsonString(neg.bodyText(), "connectionToken");
            assertNotNull(token);

            try (Socket ws = appCtx.openHttpSocket(5_000)) {
                OutputStream out = ws.getOutputStream();
                out.write(wsUpgradeHeaders("/app/chat?id=" + token, "alice").getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                BufferedInputStream in = new BufferedInputStream(ws.getInputStream());
                assertEquals(101, TomcatTestSupport.readHttpResponse(in, false).status());
                TomcatTestSupport.writeWsClientFrame(
                        out, true, 1, ("{\"protocol\":\"json\",\"version\":1}" + RS).getBytes(StandardCharsets.UTF_8));
                assertEquals("{}" + RS, readUntilRs(in));
            }
        }
    }

    /**
     * Regression test verifying concurrent SSE streams that abruptly close TCP sockets while server broadcasts
     * are flushing on {@code ioExecutor} never poison recycled Tomcat processors or cause subsequent
     * {@code POST /chat/negotiate} tokens to be rolled back into HTTP 404 on immediate SSE attach.
     *
     * @throws Exception if socket I/O or thread coordination fails
     */
    @Test
    void concurrentSseAbruptDisconnectFlushesDoNotPoisonSubsequentNegotiateTokens() throws Exception {
        try (TomcatTestSupport.RunningHost host = TomcatTestSupport.startHost(
                "", true, false, Map.of(), FullHubMvcConfig.class)) {
            SignalRServer server = host.context.getBean("signalRServer", SignalRServer.class);
            AtomicBoolean running = new AtomicBoolean(true);
            AtomicInteger negotiatedAndAttached = new AtomicInteger(0);
            AtomicReference<Throwable> firstFailure = new AtomicReference<>();
            String broadcastPayload = "b".repeat(2048);

            ExecutorService pool = Executors.newFixedThreadPool(7);
            try {
                // Broadcaster keeps SSE ioExecutor flushes active while sockets abruptly disconnect.
                pool.execute(() -> {
                    HubAudience all = new HubAudience(HubAudience.Kind.ALL, Set.of(), Set.of());
                    List<HubValue> args = List.of(new HubValue.Text(broadcastPayload));
                    while (running.get()) {
                        try {
                            server.clients("/chat").send(all, "Tick", args);
                            Thread.sleep(5);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        } catch (Throwable ignored) {
                            // Transient disconnects are expected during churn.
                        }
                    }
                });

                // 4 SSE churn workers establish SSE streams, handshake, and abruptly RST sockets mid-flush.
                for (int w = 0; w < 4; w++) {
                    pool.execute(() -> {
                        while (running.get()) {
                            Socket sse = null;
                            try {
                                TomcatTestSupport.RawHttpResponse neg =
                                        post(host, "/chat/negotiate?negotiateVersion=1", "alice", new byte[0]);
                                if (neg.status() != 200) {
                                    continue;
                                }
                                String token = TomcatTestSupport.extractJsonString(neg.bodyText(), "connectionToken");
                                if (token == null) {
                                    continue;
                                }
                                sse = host.openHttpSocket(5_000);
                                OutputStream out = sse.getOutputStream();
                                out.write(("GET /chat?id=" + token + " HTTP/1.1\r\nHost: localhost\r\nX-User: alice\r\n"
                                        + "Accept: text/event-stream\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                                out.flush();
                                BufferedInputStream in = new BufferedInputStream(sse.getInputStream());
                                TomcatTestSupport.RawHttpResponse hdrs = TomcatTestSupport.readHttpResponse(in, false);
                                if (hdrs.status() == 200) {
                                    readNextSseChunk(in, hdrs);
                                    post(
                                            host,
                                            "/chat?id=" + token,
                                            "alice",
                                            ("{\"protocol\":\"json\",\"version\":1}" + RS)
                                                    .getBytes(StandardCharsets.UTF_8));
                                    Thread.sleep(10);
                                }
                                sse.setSoLinger(true, 0);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return;
                            } catch (Throwable ignored) {
                                // Expected on abrupt resets.
                            } finally {
                                if (sse != null) {
                                    try {
                                        sse.close();
                                    } catch (Exception ignored) {
                                        // Best-effort close.
                                    }
                                }
                            }
                        }
                    });
                }

                // 2 verifier workers perform POST /negotiate -> immediate GET /chat?id=<token> SSE attach (zero 404s).
                int perWorker = 80;
                CountDownLatch verifiersDone = new CountDownLatch(2);
                for (int v = 0; v < 2; v++) {
                    pool.execute(() -> {
                        try {
                            for (int i = 0; i < perWorker && firstFailure.get() == null; i++) {
                                TomcatTestSupport.RawHttpResponse neg =
                                        post(host, "/chat/negotiate?negotiateVersion=1", "alice", new byte[0]);
                                assertEquals(200, neg.status(), "POST /chat/negotiate failed");
                                String token = TomcatTestSupport.extractJsonString(neg.bodyText(), "connectionToken");
                                assertNotNull(token, "Missing connectionToken in negotiate response");

                                try (Socket attach = host.openHttpSocket(5_000)) {
                                    OutputStream out = attach.getOutputStream();
                                    out.write(("GET /chat?id=" + token
                                            + " HTTP/1.1\r\nHost: localhost\r\nX-User: alice\r\n"
                                            + "Accept: text/event-stream\r\n\r\n")
                                            .getBytes(StandardCharsets.ISO_8859_1));
                                    out.flush();
                                    BufferedInputStream in = new BufferedInputStream(attach.getInputStream());
                                    TomcatTestSupport.RawHttpResponse resp =
                                            TomcatTestSupport.readHttpResponse(in, false);
                                    assertEquals(
                                            200,
                                            resp.status(),
                                            "Negotiated token " + token + " failed immediate SSE attach with HTTP "
                                                    + resp.status());
                                    readNextSseChunk(in, resp);
                                    negotiatedAndAttached.incrementAndGet();
                                }
                            }
                        } catch (Throwable t) {
                            firstFailure.compareAndSet(null, t);
                        } finally {
                            verifiersDone.countDown();
                        }
                    });
                }

                assertTrue(verifiersDone.await(30, TimeUnit.SECONDS), "Verifier workers timed out");
            } finally {
                running.set(false);
                pool.shutdownNow();
                pool.awaitTermination(10, TimeUnit.SECONDS);
            }

            if (firstFailure.get() != null) {
                throw new AssertionError("Concurrent SSE churn poisoned negotiate token", firstFailure.get());
            }
            assertEquals(160, negotiatedAndAttached.get());
        }
    }

    /**
     * Builds a batch of legal JSON Ping frames ({@code {"type":6}\u001e}, 11 bytes) padded with one legal ignored
     * property Ping frame to hit {@code targetBytes} exactly.
     *
     * @param targetBytes exact target length (must be at least 20)
     * @return UTF-8 bytes of exact length {@code targetBytes}
     */
    private static byte[] buildLegalBatchOfExactLength(int targetBytes) {
        byte[] ping = ("{\"type\":6}" + RS).getBytes(StandardCharsets.UTF_8); // 11 bytes
        ByteArrayOutputStream out = new ByteArrayOutputStream(targetBytes);
        while (targetBytes - out.size() >= 32) {
            out.writeBytes(ping);
        }
        int rem = targetBytes - out.size();
        // {"type":6,"p":"..."} + RS => prefix {"type":6,"p":" (15 bytes) + suffix "} + RS (3 bytes) = 18 bytes
        int padLen = rem - 18;
        String padded = "{\"type\":6,\"p\":\"" + "a".repeat(padLen) + "\"}" + RS;
        out.writeBytes(padded.getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    /**
     * Builds an oversized batch starting with a {@code Counted(label)} invocation followed by legal Ping frames to
     * reach {@code targetBytes} exactly, verifying that 413 admits zero prefix bytes.
     *
     * @param targetBytes exact target length
     * @param label unique label passed to {@code Counted}
     * @return UTF-8 bytes of exact length {@code targetBytes}
     */
    private static byte[] buildOverLimitBatchWithCounted(int targetBytes, String label) {
        byte[] first = ("{\"type\":1,\"invocationId\":\"ov\",\"target\":\"Counted\",\"arguments\":[\"" + label + "\"]}" + RS)
                .getBytes(StandardCharsets.UTF_8);
        byte[] rest = buildLegalBatchOfExactLength(targetBytes - first.length);
        ByteArrayOutputStream out = new ByteArrayOutputStream(targetBytes);
        out.writeBytes(first);
        out.writeBytes(rest);
        return out.toByteArray();
    }

    /**
     * Sends a raw HTTP/1.1 GET request with {@code X-User} test authentication header.
     *
     * @param host running host
     * @param pathAndQuery URI path and query
     * @param user test user header value
     * @return parsed raw response
     * @throws Exception on I/O error
     */
    private static TomcatTestSupport.RawHttpResponse get(
            TomcatTestSupport.RunningHost host, String pathAndQuery, String user) throws Exception {
        try (Socket s = host.openHttpSocket(10_000)) {
            String req = "GET " + pathAndQuery + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                    + "X-User: " + user + "\r\n\r\n";
            return TomcatTestSupport.sendRawHttp(s, req, new byte[0]);
        }
    }

    /**
     * Sends a raw HTTP/1.1 DELETE request with {@code X-User} test authentication header.
     *
     * @param host running host
     * @param pathAndQuery URI path and query
     * @param user test user header value
     * @return parsed raw response
     * @throws Exception on I/O error
     */
    private static TomcatTestSupport.RawHttpResponse delete(
            TomcatTestSupport.RunningHost host, String pathAndQuery, String user) throws Exception {
        try (Socket s = host.openHttpSocket(10_000)) {
            String req = "DELETE " + pathAndQuery + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                    + "X-User: " + user + "\r\n\r\n";
            return TomcatTestSupport.sendRawHttp(s, req, new byte[0]);
        }
    }

    /**
     * Sends a raw HTTP/1.1 fixed-length POST request with {@code X-User} test authentication header.
     *
     * @param host running host
     * @param pathAndQuery URI path and query
     * @param user test user header value
     * @param body request body bytes
     * @return parsed raw response
     * @throws Exception on I/O error
     */
    private static TomcatTestSupport.RawHttpResponse post(
            TomcatTestSupport.RunningHost host, String pathAndQuery, String user, byte[] body) throws Exception {
        try (Socket s = host.openHttpSocket(10_000)) {
            String req = "POST " + pathAndQuery + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                    + "X-User: " + user + "\r\nContent-Length: " + body.length + "\r\n\r\n";
            return TomcatTestSupport.sendRawHttp(s, req, body);
        }
    }

    /**
     * Sends a raw HTTP/1.1 chunked POST request split into 16 KiB chunks.
     *
     * @param host running host
     * @param pathAndQuery URI path and query
     * @param user test user header value
     * @param body complete payload bytes to chunk
     * @return parsed raw response
     * @throws Exception on I/O error
     */
    private static TomcatTestSupport.RawHttpResponse postChunked(
            TomcatTestSupport.RunningHost host, String pathAndQuery, String user, byte[] body) throws Exception {
        try (Socket s = host.openHttpSocket(10_000)) {
            ByteArrayOutputStream chunked = new ByteArrayOutputStream(body.length + 256);
            int off = 0;
            while (off < body.length) {
                int len = Math.min(16_384, body.length - off);
                chunked.writeBytes((Integer.toHexString(len) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                chunked.write(body, off, len);
                chunked.writeBytes("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                off += len;
            }
            chunked.writeBytes("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            String req = "POST " + pathAndQuery + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                    + "X-User: " + user + "\r\nTransfer-Encoding: chunked\r\n\r\n";
            return TomcatTestSupport.sendRawHttp(s, req, chunked.toByteArray());
        }
    }

    /**
     * Builds valid HTTP/1.1 WebSocket upgrade headers with a fresh RFC 6455 key.
     *
     * @param pathAndQuery URI path and query
     * @param user test user header value
     * @return raw HTTP/1.1 request headers
     */
    private static String wsUpgradeHeaders(String pathAndQuery, String user) {
        return wsUpgradeHeaders(pathAndQuery, user, "");
    }

    /**
     * Builds valid HTTP/1.1 WebSocket upgrade headers with extra optional headers.
     *
     * @param pathAndQuery URI path and query
     * @param user test user header value
     * @param extraHeaders extra CRLF-terminated headers
     * @return raw HTTP/1.1 request headers
     */
    private static String wsUpgradeHeaders(String pathAndQuery, String user, String extraHeaders) {
        return "GET " + pathAndQuery + " HTTP/1.1\r\n"
                + "Host: localhost\r\n"
                + "X-User: " + user + "\r\n"
                + "Connection: Upgrade\r\n"
                + "Upgrade: websocket\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "Sec-WebSocket-Key: " + TomcatTestSupport.randomWebSocketKey() + "\r\n"
                + extraHeaders
                + "\r\n";
    }

    /**
     * Reads WebSocket text frames until a SignalR record separator ({@code 0x1e}) is observed.
     *
     * @param in buffered WebSocket stream
     * @return complete framed text payload
     * @throws Exception on EOF or I/O failure
     */
    private static String readUntilRs(BufferedInputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        while (!sb.toString().contains(RS)) {
            TomcatTestSupport.WsFrame frame = TomcatTestSupport.readWsServerFrame(in);
            if (frame.opcode() == 1 || frame.opcode() == 0) {
                sb.append(frame.payloadText());
            }
        }
        return sb.toString();
    }

    /**
     * Reads one HTTP/1.1 SSE chunk (handling chunked transfer encoding if present).
     *
     * @param in buffered stream
     * @param headers initial response headers
     * @return decoded UTF-8 SSE chunk text
     * @throws Exception on I/O error
     */
    private static String readNextSseChunk(BufferedInputStream in, TomcatTestSupport.RawHttpResponse headers)
            throws Exception {
        String te = headers.firstHeader("transfer-encoding");
        if (te != null && te.toLowerCase(java.util.Locale.ROOT).contains("chunked")) {
            String sizeLine = TomcatTestSupport.readCrlfLine(in);
            int semi = sizeLine.indexOf(';');
            int len = Integer.parseInt((semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim(), 16);
            if (len == 0) {
                return "";
            }
            byte[] data = in.readNBytes(len);
            TomcatTestSupport.readCrlfLine(in);
            return new String(data, StandardCharsets.UTF_8);
        }
        byte[] buf = new byte[512];
        int n = in.read(buf);
        return n <= 0 ? "" : new String(buf, 0, n, StandardCharsets.UTF_8);
    }

    /** Plain MVC test configuration exposing {@code /chat} and stateful {@code /stateful} hubs. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(SignalRMvcConfiguration.class)
    static class FullHubMvcConfig {

        /** Shared observable state for hub callbacks. */
        static final class HubState {
            final List<String> countedCalls = new CopyOnWriteArrayList<>();
            final AtomicInteger countedTotal = new AtomicInteger(0);
            final AtomicReference<String> lastConnectionId = new AtomicReference<>();
            final CountDownLatch connectedLatch = new CountDownLatch(1);
            final AtomicInteger statefulConnectCount = new AtomicInteger(0);
            final AtomicReference<String> lastStatefulConnectionId = new AtomicReference<>();

            /** Creates a fresh hub state holder. */
            HubState() {
            }
        }

        /**
         * Registers the observable hub state holder.
         *
         * @return hub state
         */
        @Bean
        HubState hubState() {
            return new HubState();
        }

        /**
         * Registers an identity resolver authenticating via the {@code X-User} test header.
         *
         * @return identity resolver
         */
        @Bean
        SignalRIdentityResolver identityResolver() {
            return (request, queryToken) -> {
                String user = request.getHeader("X-User");
                if (user == null || user.isBlank()) {
                    return Optional.empty();
                }
                return Optional.of(new HubIdentity(
                        true, "https://test-issuer", "t1", user, Optional.of(user), Map.of(), Optional.empty()));
            };
        }

        /**
         * Registers the standard {@code /chat} hub with {@code Echo} and {@code Counted} methods.
         *
         * @param state shared state holder
         * @return chat endpoint
         */
        @Bean
        HubEndpoint chatHub(HubState state) {
            return buildHub("/chat", false, state);
        }

        /**
         * Registers the stateful-reconnect-enabled {@code /stateful} hub.
         *
         * @param state shared state holder
         * @return stateful endpoint
         */
        @Bean
        HubEndpoint statefulHub(HubState state) {
            return buildHub("/stateful", true, state);
        }

        /**
         * Builds a hub endpoint with {@code Echo}, {@code Counted}, and lifecycle tracking.
         *
         * @param path hub path
         * @param stateful whether stateful reconnect is enabled
         * @param state observable state
         * @return built hub endpoint
         */
        private static HubEndpoint buildHub(String path, boolean stateful, HubState state) {
            HubAccess access = new HubAccess() {
                /** Allows authenticated callers. @param p path @param id identity @return authenticated */
                @Override
                public boolean allowConnection(String p, HubIdentity id) {
                    return id.authenticated();
                }

                /** Allows all invocations. @param call call @param target target @return true */
                @Override
                public boolean allowInvocation(HubCall call, String target) {
                    return true;
                }
            };
            HubLifecycle lifecycle = new HubLifecycle() {
                /** Records logical connection creation. @param connection connection @return completed stage */
                @Override
                public CompletionStage<Void> connected(HubConnection connection) {
                    if (stateful) {
                        state.statefulConnectCount.incrementAndGet();
                        state.lastStatefulConnectionId.set(connection.connectionId());
                    } else {
                        state.lastConnectionId.set(connection.connectionId());
                        state.connectedLatch.countDown();
                    }
                    return CompletableFuture.completedStage(null);
                }

                /** Completes disconnect cleanly. @param connection connection @param reason reason @return completed stage */
                @Override
                public CompletionStage<Void> disconnected(HubConnection connection, Optional<HubFailure> reason) {
                    return CompletableFuture.completedStage(null);
                }
            };
            return HubEndpoint.builder(path, access)
                    .statefulReconnect(stateful)
                    .lifecycle(lifecycle)
                    .method(
                            "Echo",
                            args -> args.next(HubCodecs.text()),
                            HubCodecs.text(),
                            (call, msg) -> CompletableFuture.completedFuture(msg))
                    .method(
                            "Counted",
                            args -> args.next(HubCodecs.text()),
                            HubCodecs.int32(),
                            (call, label) -> {
                                state.countedCalls.add(label);
                                return CompletableFuture.completedFuture(state.countedTotal.incrementAndGet());
                            })
                    .build();
        }
    }
}
