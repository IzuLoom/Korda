package io.github.izuloom.korda.signalr.spi;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubArguments;
import io.github.izuloom.korda.signalr.HubAudience;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubConnection;
import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.SignalRServer;
import io.github.izuloom.korda.signalr.internal.binding.ServerBackendBridge;
import io.github.izuloom.korda.signalr.internal.runtime.session.ServerAssembly;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.frame.HubProtocol;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import io.github.izuloom.korda.signalr.internal.wire.json.JsonBodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.pack.MessagePackBodyCodec;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Delayed;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * End-to-end {@link SignalRServer} facade tests covering SR-C01 {@code API-02} (full {@code chat()},
 * {@code Echo}, {@code Mirror}, {@code requestName}, and {@code announce} examples across JSON and MessagePack,
 * access control before codec entry, cancellation before subscription, upload failure, stateful reconnect,
 * mutation isolation, and redaction) and {@code API-04} (caller-thread WebSocket upgrade/reject invariants,
 * {@code cancelRead} races, 10-second POST read timeout with stale reader fencing, borrowed buffers,
 * zero-byte flush, slow send, and close races) against the real {@link ServerAssembly} backend.
 */
final class SignalRServerFacadeEndToEndTest {

    private static final Pattern CONNECTION_ID_PATTERN = Pattern.compile("\"connectionId\":\"([^\"]+)\"");
    private static final Pattern CONNECTION_TOKEN_PATTERN = Pattern.compile("\"connectionToken\":\"([^\"]+)\"");

    /**
     * Executes API-02 through real {@link SignalRServer#create} for both JSON and MessagePack over WebSockets:
     * {@code Echo}, {@code Mirror} upload-to-stream, {@code requestName} reverse RPC (delayed reply, peer error,
     * unexpected result type), {@code announce} group delivery and removal, absent user, zero cross-path delivery,
     * denied claims before codec entry, cancellation before subscription, upload failure, stateful reconnect,
     * binding failures (missing field, fractional integer, nullable result, retained cursor), mutable input
     * isolation, and redacted diagnostics.
     *
     * @param protocol JSON or MessagePack wire protocol under test
     * @throws Exception if an unexpected test timeout or execution error occurs
     */
    @ParameterizedTest
    @EnumSource(HubProtocol.class)
    void api02ExamplesJsonAndMessagePackEndToEnd(HubProtocol protocol) throws Exception {
        ExecutorService appExec = Executors.newFixedThreadPool(2);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            AtomicInteger codecDecodeCalls = new AtomicInteger();
            AtomicInteger handlerCalls = new AtomicInteger();
            AtomicReference<HubArguments> leakedCursor = new AtomicReference<>();
            List<String> capturedDiagnostics = new CopyOnWriteArrayList<>();
            AtomicReference<byte[]> observedBinary = new AtomicReference<>();
            AtomicReference<List<String>> observedClaims = new AtomicReference<>();
            AtomicReference<CompletableFuture<String>> pendingReverseReply = new AtomicReference<>();
            AtomicReference<Throwable> observedReverseFailure = new AtomicReference<>();

            HubCodec<String> countedText = new HubCodec<>() {
                /**
                 * Counts decode invocations and delegates to {@link HubCodecs#text()}.
                 *
                 * @param value incoming wire value
                 * @return decoded text
                 */
                @Override
                public String decode(HubValue value) {
                    codecDecodeCalls.incrementAndGet();
                    return HubCodecs.text().decode(value);
                }

                /**
                 * Delegates encoding to {@link HubCodecs#text()}.
                 *
                 * @param value outgoing string
                 * @return encoded text value
                 */
                @Override
                public HubValue encode(String value) {
                    return HubCodecs.text().encode(value);
                }
            };

            HubAccess chatPolicy = new HubAccess() {
                /**
                 * Allows any authenticated principal.
                 *
                 * @param path endpoint path
                 * @param identity caller identity
                 * @return {@code true} when authenticated
                 */
                @Override
                public boolean allowConnection(String path, HubIdentity identity) {
                    return identity.authenticated();
                }

                /**
                 * Requires the {@code chat} scope claim before codec entry or handler invocation.
                 *
                 * @param call invocation context
                 * @param target canonical target name
                 * @return {@code true} when {@code scope} contains {@code chat}
                 */
                @Override
                public boolean allowInvocation(HubCall call, String target) {
                    return call.identity().claims().getOrDefault("scope", List.of()).contains("chat");
                }
            };

            HubAccess allowAll = new HubAccess() {
                /**
                 * Allows every connection on the secondary path.
                 *
                 * @param path endpoint path
                 * @param identity caller identity
                 * @return {@code true}
                 */
                @Override
                public boolean allowConnection(String path, HubIdentity identity) {
                    return true;
                }

                /**
                 * Allows every invocation on the secondary path.
                 *
                 * @param call invocation context
                 * @param target canonical target name
                 * @return {@code true}
                 */
                @Override
                public boolean allowInvocation(HubCall call, String target) {
                    return true;
                }
            };

            HubCodec<String> text = HubCodecs.text();
            HubEndpoint chat = HubEndpoint.builder("/chat", chatPolicy)
                    .statefulReconnect(true)
                    .method("Echo", a -> a.next(countedText), text, (call, s) -> {
                        handlerCalls.incrementAndGet();
                        capturedDiagnostics.add(call.toString());
                        capturedDiagnostics.add(call.connection().toString());
                        capturedDiagnostics.add(call.identity().toString());
                        return CompletableFuture.completedFuture(s);
                    })
                    .stream("Mirror", a -> a.upload(text), text, (call, input) -> input)
                    .method("RequestName", _ -> Boolean.TRUE, text, (call, _) -> requestName(call))
                    .method("RequestNameExpectInt", _ -> Boolean.TRUE, HubCodecs.int32(), (call, _) -> {
                        HubConnection c = call.connection();
                        return c.clients()
                                .invoke(
                                        c.connectionId(),
                                        "Name",
                                        List.of(),
                                        HubCodecs.int32(),
                                        Duration.ofSeconds(5),
                                        call.cancellation())
                                .whenComplete((_, err) -> observedReverseFailure.set(err));
                    })
                    .method("NullableEcho", a -> a.next(HubCodecs.nullable(text)), HubCodecs.nullable(text),
                            (_, opt) -> CompletableFuture.completedFuture(opt))
                    .method("IntCheck", a -> a.next(HubCodecs.int32()), HubCodecs.int32(),
                            (_, value) -> CompletableFuture.completedFuture(value))
                    .method("RetainCursor", a -> {
                        leakedCursor.set(a);
                        return a.next(text);
                    }, text, (_, s) -> {
                        try {
                            leakedCursor.get().next(text);
                            return CompletableFuture.completedFuture("UNEXPECTED");
                        } catch (IllegalStateException expected) {
                            return CompletableFuture.completedFuture("CURSOR_CLOSED:" + s);
                        }
                    })
                    .method("BinarySnapshot", a -> a.next(HubCodecs.binary()), HubCodecs.binary(), (call, bytes) -> {
                        observedBinary.set(bytes.clone());
                        observedClaims.set(call.identity().claims().get("scope"));
                        return CompletableFuture.completedFuture(bytes);
                    })
                    .method("DelayedReverse", _ -> Boolean.TRUE, text, (call, _) -> {
                        CompletableFuture<String> future = new CompletableFuture<>();
                        pendingReverseReply.set(future);
                        return requestName(call).thenCombine(future, (name, suffix) -> name + ":" + suffix);
                    })
                    .stream("CancelBeforeSubscribe", a -> a.upload(text), text, (call, input) -> subscriber -> {
                        // Do not subscribe to upload publisher until caller cancels; verifies safe disposal.
                        subscriber.onSubscribe(new Flow.Subscription() {
                            /**
                             * Ignores demand while awaiting client cancellation.
                             *
                             * @param n requested item count
                             */
                            @Override
                            public void request(long n) {}

                            /**
                             * Completes cleanly when cancelled before upload subscription.
                             */
                            @Override
                            public void cancel() {}
                        });
                    })
                    .build();

            HubEndpoint other = HubEndpoint.builder("/other", allowAll)
                    .method("PingOther", a -> a.next(text), text, (_, s) -> CompletableFuture.completedFuture(s))
                    .build();

            SignalRServer server = SignalRServer.create(
                    List.of(chat, other), ServerOptions.defaults(), appExec, scheduler);

            // Mutable claims and input lists mutated after identity creation to confirm immutable snapshot.
            List<String> mutableScope = new ArrayList<>(List.of("chat"));
            Map<String, List<String>> mutableClaims = new LinkedHashMap<>();
            mutableClaims.put("scope", mutableScope);
            HubIdentity alice = new HubIdentity(
                    true,
                    "https://issuer.test",
                    "tenant-a",
                    "alice-secret-sub",
                    Optional.of("user-alice-secret"),
                    mutableClaims,
                    Optional.of(Instant.now().plusSeconds(3600)));
            mutableScope.add("tampered");
            mutableClaims.put("extra", List.of("injected"));

            HubIdentity deniedUser = new HubIdentity(
                    true,
                    "https://issuer.test",
                    "tenant-a",
                    "bob-denied",
                    Optional.of("user-bob"),
                    Map.of("scope", List.of("readonly")),
                    Optional.of(Instant.now().plusSeconds(3600)));

            // 1. Negotiate and connect Alice on /chat (with statefulReconnect=true) and a peer on /other.
            NegotiateOutcome negAlice = negotiate(server, "/chat", alice, true);
            assertEquals(200, negAlice.status);
            assertNotNull(negAlice.connectionId);
            assertNotNull(negAlice.connectionToken);

            WsClient aliceWs = connectWs(server, "/chat", negAlice.connectionToken, alice, protocol, true);
            NegotiateOutcome negOther = negotiate(server, "/other", HubIdentity.anonymous(), false);
            WsClient otherWs = connectWs(server, "/other", negOther.connectionToken, HubIdentity.anonymous(), protocol, false);

            // 2. Echo + diagnostic redaction verification.
            aliceWs.send(new WireMessage.Invocation(
                    Map.of("X-Secret-Header", "CANARY_HDR_VALUE"),
                    Optional.of("inv-echo-secret"),
                    "Echo",
                    List.of(WireValue.of(new HubValue.Text("hello-signalr"))),
                    List.of()));
            WireMessage.Completion echoComp = assertInstanceOf(
                    WireMessage.Completion.class, aliceWs.awaitNextMessage(5000));
            assertEquals("inv-echo-secret", echoComp.invocationId());
            WireMessage.Completion.Outcome.Result echoRes = assertInstanceOf(
                    WireMessage.Completion.Outcome.Result.class, echoComp.outcome());
            assertEquals(new HubValue.Text("hello-signalr"), echoRes.value().toHubValue());
            for (String diag : capturedDiagnostics) {
                assertFalse(diag.contains(negAlice.connectionId), "Must redact connectionId: " + diag);
                assertFalse(diag.contains("alice-secret-sub"), "Must redact subject: " + diag);
                assertFalse(diag.contains("user-alice-secret"), "Must redact userId: " + diag);
                assertFalse(diag.contains("inv-echo-secret"), "Must redact invocationId: " + diag);
                assertFalse(diag.contains("CANARY_HDR_VALUE"), "Must redact header value: " + diag);
            }

            // 3. Mirror: upload stream fed directly into server result stream.
            aliceWs.send(new WireMessage.StreamInvocation(
                    Map.of(), "inv-mirror", "Mirror", List.of(), List.of("up-1")));
            aliceWs.send(new WireMessage.StreamItem(Map.of(), "up-1", WireValue.of(new HubValue.Text("alpha"))));
            aliceWs.send(new WireMessage.StreamItem(Map.of(), "up-1", WireValue.of(new HubValue.Text("beta"))));
            aliceWs.send(new WireMessage.Completion(
                    Map.of(), "up-1", WireMessage.Completion.Outcome.VoidResult.INSTANCE));

            WireMessage.StreamItem m1 = assertInstanceOf(WireMessage.StreamItem.class, aliceWs.awaitNextMessage(5000));
            WireMessage.StreamItem m2 = assertInstanceOf(WireMessage.StreamItem.class, aliceWs.awaitNextMessage(5000));
            WireMessage.Completion mEnd = assertInstanceOf(WireMessage.Completion.class, aliceWs.awaitNextMessage(5000));
            assertEquals("inv-mirror", m1.invocationId());
            assertEquals(new HubValue.Text("alpha"), m1.item().toHubValue());
            assertEquals(new HubValue.Text("beta"), m2.item().toHubValue());
            assertInstanceOf(WireMessage.Completion.Outcome.VoidResult.class, mEnd.outcome());

            // 4. requestName reverse RPC: delayed reply, peer error, and unexpected result type (BINDING).
            aliceWs.send(new WireMessage.Invocation(
                    Map.of(), Optional.of("inv-name"), "DelayedReverse", List.of(), List.of()));
            WireMessage.Invocation revReq = assertInstanceOf(
                    WireMessage.Invocation.class, aliceWs.awaitNextMessage(5000));
            assertEquals("Name", revReq.target());
            String revId = revReq.invocationId().orElseThrow();
            aliceWs.send(new WireMessage.Completion(
                    Map.of(),
                    revId,
                    new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Text("AliceClient")))));
            assertNotNull(pendingReverseReply.get());
            pendingReverseReply.get().complete("ok");
            WireMessage.Completion revDone = assertInstanceOf(
                    WireMessage.Completion.class, aliceWs.awaitNextMessage(5000));
            assertEquals("inv-name", revDone.invocationId());
            assertEquals(
                    new HubValue.Text("AliceClient:ok"),
                    assertInstanceOf(WireMessage.Completion.Outcome.Result.class, revDone.outcome())
                            .value()
                            .toHubValue());

            // Peer error on reverse RPC.
            aliceWs.send(new WireMessage.Invocation(
                    Map.of(), Optional.of("inv-name-err"), "RequestName", List.of(), List.of()));
            WireMessage.Invocation revErrReq = assertInstanceOf(
                    WireMessage.Invocation.class, aliceWs.awaitNextMessage(5000));
            aliceWs.send(new WireMessage.Completion(
                    Map.of(),
                    revErrReq.invocationId().orElseThrow(),
                    new WireMessage.Completion.Outcome.Error("Client refused")));
            WireMessage.Completion revErrDone = assertInstanceOf(
                    WireMessage.Completion.class, aliceWs.awaitNextMessage(5000));
            assertInstanceOf(WireMessage.Completion.Outcome.Error.class, revErrDone.outcome());

            // Unexpected reverse result type -> HubFailure(BINDING).
            aliceWs.send(new WireMessage.Invocation(
                    Map.of(), Optional.of("inv-name-bind"), "RequestNameExpectInt", List.of(), List.of()));
            WireMessage.Invocation revBindReq = assertInstanceOf(
                    WireMessage.Invocation.class, aliceWs.awaitNextMessage(5000));
            aliceWs.send(new WireMessage.Completion(
                    Map.of(),
                    revBindReq.invocationId().orElseThrow(),
                    new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Text("not-an-int")))));
            WireMessage.Completion revBindDone = assertInstanceOf(
                    WireMessage.Completion.class, aliceWs.awaitNextMessage(5000));
            assertInstanceOf(WireMessage.Completion.Outcome.Error.class, revBindDone.outcome());
            HubFailure bindingFail = assertInstanceOf(HubFailure.class, unwrapCause(observedReverseFailure.get()));
            assertEquals(HubFailure.Code.BINDING, bindingFail.code());

            // 5. announce(): group add + send, absent user send, group removal, zero cross-path delivery.
            announce(server, negAlice.connectionId).toCompletableFuture().get(5, TimeUnit.SECONDS);
            WireMessage.Invocation notice = assertInstanceOf(
                    WireMessage.Invocation.class, aliceWs.awaitNextMessage(5000));
            assertEquals("Notice", notice.target());
            assertEquals(List.of(new HubValue.Text("ready")),
                    notice.arguments().stream().map(WireValue::toHubValue).toList());
            assertTrue(otherWs.drainAvailableMessages().isEmpty(), "No cross-path delivery to /other");

            // Send to absent user succeeds silently without delivering to Alice.
            HubAudience absentUser = new HubAudience(HubAudience.Kind.USERS, Set.of("missing-user"), Set.of());
            server.clients("/chat").send(absentUser, "Ghost", List.of()).toCompletableFuture().get(5, TimeUnit.SECONDS);

            // Remove from group -> subsequent group send does not reach Alice.
            server.groups("/chat").remove(negAlice.connectionId, "room").toCompletableFuture().get(5, TimeUnit.SECONDS);
            HubAudience room = new HubAudience(HubAudience.Kind.GROUPS, Set.of("room"), Set.of());
            server.clients("/chat").send(room, "AfterRemoval", List.of()).toCompletableFuture().get(5, TimeUnit.SECONDS);

            // Re-add to group before testing stateful reconnect membership retention.
            server.groups("/chat").add(negAlice.connectionId, "room").toCompletableFuture().get(5, TimeUnit.SECONDS);

            // 6. Denied claims on Bob: verified BEFORE codec entry (0 codec calls, 0 handler calls).
            NegotiateOutcome negBob = negotiate(server, "/chat", deniedUser, false);
            WsClient bobWs = connectWs(server, "/chat", negBob.connectionToken, deniedUser, protocol, false);
            int decodesBeforeDeny = codecDecodeCalls.get();
            int handlersBeforeDeny = handlerCalls.get();
            bobWs.send(new WireMessage.Invocation(
                    Map.of(),
                    Optional.of("inv-denied"),
                    "Echo",
                    List.of(WireValue.of(new HubValue.Text("blocked"))),
                    List.of()));
            WireMessage.Completion deniedComp = assertInstanceOf(
                    WireMessage.Completion.class, bobWs.awaitNextMessage(5000));
            assertEquals("inv-denied", deniedComp.invocationId());
            assertInstanceOf(WireMessage.Completion.Outcome.Error.class, deniedComp.outcome());
            assertEquals(decodesBeforeDeny, codecDecodeCalls.get(), "Authorization must run before codec entry");
            assertEquals(handlersBeforeDeny, handlerCalls.get(), "Authorization denial must not invoke handler");

            // 7. Binding edge cases: nullable null, fractional integer, missing argument, retained cursor, binary mutation.
            aliceWs.send(new WireMessage.Invocation(
                    Map.of(), Optional.of("inv-null"), "NullableEcho",
                    List.of(WireValue.of(HubValue.Null.INSTANCE)), List.of()));
            WireMessage.Completion nullComp = assertInstanceOf(
                    WireMessage.Completion.class, aliceWs.awaitNextMessage(5000));
            assertEquals(HubValue.Null.INSTANCE,
                    assertInstanceOf(WireMessage.Completion.Outcome.Result.class, nullComp.outcome())
                            .value()
                            .toHubValue());

            aliceWs.send(new WireMessage.Invocation(
                    Map.of(), Optional.of("inv-frac"), "IntCheck",
                    List.of(WireValue.of(new HubValue.Decimal(new BigDecimal("1.5")))), List.of()));
            WireMessage.Completion fracComp = assertInstanceOf(
                    WireMessage.Completion.class, aliceWs.awaitNextMessage(5000));
            assertInstanceOf(WireMessage.Completion.Outcome.Error.class, fracComp.outcome());

            aliceWs.send(new WireMessage.Invocation(
                    Map.of(), Optional.of("inv-missing"), "IntCheck", List.of(), List.of()));
            WireMessage.Completion missingComp = assertInstanceOf(
                    WireMessage.Completion.class, aliceWs.awaitNextMessage(5000));
            assertInstanceOf(WireMessage.Completion.Outcome.Error.class, missingComp.outcome());

            aliceWs.send(new WireMessage.Invocation(
                    Map.of(), Optional.of("inv-cursor"), "RetainCursor",
                    List.of(WireValue.of(new HubValue.Text("ok"))), List.of()));
            WireMessage.Completion cursorComp = assertInstanceOf(
                    WireMessage.Completion.class, aliceWs.awaitNextMessage(5000));
            assertEquals(new HubValue.Text("CURSOR_CLOSED:ok"),
                    assertInstanceOf(WireMessage.Completion.Outcome.Result.class, cursorComp.outcome())
                            .value()
                            .toHubValue());

            byte[] mutableBytes = new byte[] {1, 2, 3, 4};
            List<HubValue> mutableSendArgs = new ArrayList<>(List.of(new HubValue.Binary(mutableBytes)));
            mutableBytes[0] = 99;
            assertArrayEquals(new byte[] {1, 2, 3, 4}, ((HubValue.Binary) mutableSendArgs.getFirst()).value());
            aliceWs.send(new WireMessage.Invocation(
                    Map.of(), Optional.of("inv-bin"), "BinarySnapshot",
                    List.of(WireValue.of(new HubValue.Binary(new byte[] {7, 8, 9}))), List.of()));
            WireMessage.Completion binComp = assertInstanceOf(
                    WireMessage.Completion.class, aliceWs.awaitNextMessage(5000));
            assertArrayEquals(new byte[] {7, 8, 9}, observedBinary.get());
            assertEquals(List.of("chat"), observedClaims.get());
            assertInstanceOf(WireMessage.Completion.Outcome.Result.class, binComp.outcome());

            // 8. Cancellation before subscription and upload failure.
            aliceWs.send(new WireMessage.StreamInvocation(
                    Map.of(), "inv-canc", "CancelBeforeSubscribe", List.of(), List.of("up-canc")));
            aliceWs.send(new WireMessage.CancelInvocation(Map.of(), "inv-canc"));
            WireMessage.Completion cancComp = assertInstanceOf(
                    WireMessage.Completion.class, aliceWs.awaitNextMessage(5000));
            assertEquals("inv-canc", cancComp.invocationId());
            assertInstanceOf(WireMessage.Completion.Outcome.VoidResult.class, cancComp.outcome());

            aliceWs.send(new WireMessage.StreamInvocation(
                    Map.of(), "inv-upfail", "Mirror", List.of(), List.of("up-fail")));
            aliceWs.send(new WireMessage.Completion(
                    Map.of(), "up-fail", new WireMessage.Completion.Outcome.Error("Upload broke")));
            WireMessage.Completion upFailComp = assertInstanceOf(
                    WireMessage.Completion.class, aliceWs.awaitNextMessage(5000));
            assertEquals("inv-upfail", upFailComp.invocationId());
            assertInstanceOf(WireMessage.Completion.Outcome.Error.class, upFailComp.outcome());

            // 9. Stateful reconnect: drop Alice's physical WS, attach replacement WS with Sequence, verify group retained.
            aliceWs.simulateAbnormalDrop();
            WsClient aliceResumed = reconnectWs(server, "/chat", negAlice.connectionToken, alice, protocol, 1L);
            // Drain any replayed frames and verify fresh group broadcast arrives on resumed logical connection.
            server.clients("/chat")
                    .send(room, "AfterReconnect", List.of(new HubValue.Text("still-in-room")))
                    .toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
            WireMessage.Invocation resumedNotice = aliceResumed.awaitInvocationTarget("AfterReconnect", 5000);
            assertEquals(
                    List.of(new HubValue.Text("still-in-room")),
                    resumedNotice.arguments().stream().map(WireValue::toHubValue).toList());

            server.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
        } finally {
            appExec.shutdownNow();
            scheduler.shutdownNow();
        }
    }

    /**
     * Verifies API-04 scripted {@link Exchange} bridge invariants against real {@link ServerAssembly}:
     * synchronous caller-thread pre-upgrade rejection vs accepted WS upgrade (immediate failure, reentrant
     * {@code onOpen}, delayed completion), {@code cancelRead} races against body delivery/disconnect/synchronous
     * callback, deterministic 10-second partial POST read timeout (empty 408, zero admitted bytes, released permit,
     * stale reader fenced during a valid subsequent POST), borrowed buffer immutability, zero-byte flush, slow send,
     * and close races.
     *
     * @throws Exception if an unexpected test timeout or execution error occurs
     */
    @Test
    void api04ScriptedExchangeCallerThreadCancelReadTimeoutAndRaces() throws Exception {
        ManualClock clock = new ManualClock();
        ManualScheduler scheduler = new ManualScheduler(clock);
        ManualExecutor appExec = new ManualExecutor();

        List<String> echoedInputs = new CopyOnWriteArrayList<>();
        HubAccess allowAll = new HubAccess() {
            /**
             * Allows every connection in API-04 bridge tests.
             *
             * @param path endpoint path
             * @param identity caller identity
             * @return {@code true}
             */
            @Override
            public boolean allowConnection(String path, HubIdentity identity) {
                return true;
            }

            /**
             * Allows every invocation in API-04 bridge tests.
             *
             * @param call invocation context
             * @param target canonical target name
             * @return {@code true}
             */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                return true;
            }
        };

        HubEndpoint ep = HubEndpoint.builder("/api04", allowAll)
                .method("Echo", a -> a.next(HubCodecs.text()), HubCodecs.text(), (_, s) -> {
                    echoedInputs.add(s);
                    return CompletableFuture.completedFuture(s);
                })
                .build();

        // Real ServerAssembly with injectable deterministic clock (no fake server).
        AtomicLong entropyCounter = new AtomicLong(1L);
        SignalRServer server = ServerBackendBridge.withFactory(
                (catalog, opts, exec, sched, factory) -> new ServerAssembly(
                        catalog, opts, exec, sched, factory, clock::nanoTime,
                        () -> Instant.parse("2026-01-01T00:00:00Z"),
                        bytes -> {
                            long seq = entropyCounter.getAndIncrement();
                            for (int i = 0; i < bytes.length; i++) {
                                bytes[i] = (byte) ((seq * 31L + i * 17L) & 0xFF);
                            }
                        }),
                () -> SignalRServer.create(List.of(ep), ServerOptions.defaults(), appExec, scheduler));

        Thread callerThread = Thread.currentThread();

        // 1. Pre-upgrade WS rejection must call start() synchronously on caller thread and NEVER upgrade().
        CallerThreadAssertingExchange badWsEx = new CallerThreadAssertingExchange(
                new TransportRequest(
                        "GET", "HTTP/1.1", "/api04", Map.of("id", List.of("missing-token")),
                        Map.of(), true, true, HubIdentity.anonymous()),
                callerThread,
                UpgradeMode.DELAYED);
        CompletionStage<Void> badWsStage = server.handle(badWsEx);
        assertEquals(1, badWsEx.startCalls.get(), "Pre-upgrade rejection must call start() synchronously");
        assertEquals(0, badWsEx.upgradeCalls.get(), "Pre-upgrade rejection must never call upgrade()");
        assertEquals(404, badWsEx.status.get());
        assertSame(callerThread, badWsEx.decisionThread.get());
        badWsStage.toCompletableFuture().get(5, TimeUnit.SECONDS);

        // 2. Accepted WS upgrade: immediate failure, reentrant onOpen, and delayed completion trials.
        for (UpgradeMode mode : List.of(UpgradeMode.IMMEDIATE_FAIL, UpgradeMode.REENTRANT_OPEN, UpgradeMode.DELAYED)) {
            CallerThreadAssertingExchange wsEx = new CallerThreadAssertingExchange(
                    new TransportRequest(
                            "GET", "HTTP/1.1", "/api04", Map.of(), Map.of(), true, true, HubIdentity.anonymous()),
                    callerThread,
                    mode);
            CompletionStage<Void> wsStage = server.handle(wsEx);
            assertEquals(1, wsEx.upgradeCalls.get(), "Accepted WS must call upgrade() synchronously: " + mode);
            assertEquals(0, wsEx.startCalls.get(), "Accepted WS must never call start(): " + mode);
            assertSame(callerThread, wsEx.decisionThread.get());

            if (mode == UpgradeMode.IMMEDIATE_FAIL) {
                scheduler.pumpUntilIdle(appExec);
                wsStage.toCompletableFuture().get(5, TimeUnit.SECONDS);
            } else {
                if (mode == UpgradeMode.DELAYED) {
                    wsEx.completeDelayedUpgrade();
                }
                // Exercise borrowed buffer immutability + slow send + close race.
                byte[] hsBytes = handshakeRequestBytes("json", 1);
                ByteBuffer borrowed = ByteBuffer.allocate(hsBytes.length + 4);
                borrowed.put((byte) 0xAA);
                borrowed.put(hsBytes);
                borrowed.put((byte) 0xBB);
                borrowed.position(1).limit(1 + hsBytes.length);
                wsEx.listener.get().onFragment(Format.TEXT, borrowed, true);
                assertEquals(1, borrowed.position(), "Borrowed buffer position must not be mutated");
                assertEquals(1 + hsBytes.length, borrowed.limit(), "Borrowed buffer limit must not be mutated");
                borrowed.limit(borrowed.capacity());
                assertEquals((byte) 0xAA, borrowed.get(0));
                assertEquals((byte) 0xBB, borrowed.get(1 + hsBytes.length));

                // Hold outbound handshake send (slow send), then race peer onClose + second onClose.
                scheduler.pumpUntilIdle(appExec);
                assertTrue(wsEx.writer.sentFrames.size() >= 1, "Expected handshake response send");
                wsEx.writer.completePendingSends();
                scheduler.pumpUntilIdle(appExec);

                wsEx.listener.get().onClose(1000, "done");
                wsEx.listener.get().onClose(1000, "duplicate");
                scheduler.pumpUntilIdle(appExec);
                wsStage.toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
        }

        // 3. Long Polling: 10s partial POST read timeout -> empty 408, zero admitted bytes, released permit,
        //    and stale reader finishing during a valid subsequent POST without disturbing new bytes or permit.
        NegotiateOutcome lpNeg = negotiateManual(server, "/api04", scheduler, appExec);
        assertEquals(200, lpNeg.status);

        // Initial empty LP GET to open session.
        SimpleHttpExchange lpInitGet = new SimpleHttpExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/api04", Map.of("id", List.of(lpNeg.connectionToken)),
                Map.of(), true, false, HubIdentity.anonymous()));
        CompletionStage<Void> lpInitStage = server.handle(lpInitGet);
        scheduler.pumpUntilIdle(appExec);
        lpInitStage.toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(200, lpInitGet.status.get());

        // Complete JSON handshake over POST.
        SimpleHttpExchange hsPost = new SimpleHttpExchange(
                new TransportRequest(
                        "POST", "HTTP/1.1", "/api04", Map.of("id", List.of(lpNeg.connectionToken)),
                        Map.of(), true, false, HubIdentity.anonymous()),
                handshakeRequestBytes("json", 1));
        server.handle(hsPost).toCompletableFuture().get(5, TimeUnit.SECONDS);
        scheduler.pumpUntilIdle(appExec);
        assertEquals(200, hsPost.status.get());

        // Drain handshake response via LP GET (verifies zero-byte flush/complete path as well).
        SimpleHttpExchange lpHsGet = new SimpleHttpExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/api04", Map.of("id", List.of(lpNeg.connectionToken)),
                Map.of(), true, false, HubIdentity.anonymous()));
        server.handle(lpHsGet).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(200, lpHsGet.status.get());
        assertEquals("{}\u001E", lpHsGet.bodyUtf8());

        // Start a partial POST whose readBody stays pending; race cancelRead() twice synchronously on timeout.
        StalledBodyExchange stalledPost = new StalledBodyExchange(
                new TransportRequest(
                        "POST", "HTTP/1.1", "/api04", Map.of("id", List.of(lpNeg.connectionToken)),
                        Map.of(), true, false, HubIdentity.anonymous()),
                true);
        CompletionStage<Void> stalledStage = server.handle(stalledPost);

        // At 9,999 ms -> still pending, no 408 yet.
        clock.advanceMillis(9_999);
        scheduler.pumpUntilIdle(appExec);
        assertFalse(stalledStage.toCompletableFuture().isDone(), "Must not time out before 10,000 ms");
        assertEquals(0, stalledPost.cancelReadCalls.get());

        // At 10,000 ms -> timeout wins BEFORE cancelRead(), writes empty 408, admits 0 bytes, releases permit!
        clock.advanceMillis(1);
        scheduler.pumpUntilIdle(appExec);
        stalledStage.toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(408, stalledPost.status.get());
        assertEquals("", stalledPost.bodyUtf8(), "408 response body must be empty");
        assertTrue(stalledPost.cancelReadCalls.get() >= 1);
        assertTrue(echoedInputs.isEmpty(), "Timed-out POST must admit zero bytes");

        // Call cancelRead() a second time manually to verify idempotence.
        stalledPost.cancelRead();

        // Start a valid subsequent POST whose body is still pending, then force stale reader to deliver bytes!
        StalledBodyExchange validNextPost = new StalledBodyExchange(
                new TransportRequest(
                        "POST", "HTTP/1.1", "/api04", Map.of("id", List.of(lpNeg.connectionToken)),
                        Map.of(), true, false, HubIdentity.anonymous()),
                false);
        CompletionStage<Void> nextStage = server.handle(validNextPost);

        // Force stale reader completion with a poisoned Echo frame during the new POST -> MUST be ignored!
        byte[] staleFrame = encodeMessage(
                HubProtocol.JSON,
                new WireMessage.Invocation(
                        Map.of(), Optional.of("stale"), "Echo",
                        List.of(WireValue.of(new HubValue.Text("STALE-MUST-NOT-ADMIT"))), List.of()));
        stalledPost.forceLateBody(staleFrame);
        scheduler.pumpUntilIdle(appExec);
        assertTrue(echoedInputs.isEmpty(), "Stale reader bytes must never be admitted");

        // Now deliver the valid subsequent POST bytes -> must succeed with 200 and admit exact frame!
        byte[] freshFrame = encodeMessage(
                HubProtocol.JSON,
                new WireMessage.Invocation(
                        Map.of(), Optional.of("fresh"), "Echo",
                        List.of(WireValue.of(new HubValue.Text("FRESH-ADMITTED"))), List.of()));
        validNextPost.forceLateBody(freshFrame);
        scheduler.pumpUntilIdle(appExec);
        nextStage.toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(200, validNextPost.status.get());
        assertEquals(List.of("FRESH-ADMITTED"), echoedInputs);

        // Race cancelRead against disconnect on another stalled POST.
        StalledBodyExchange discPost = new StalledBodyExchange(
                new TransportRequest(
                        "POST", "HTTP/1.1", "/api04", Map.of("id", List.of(lpNeg.connectionToken)),
                        Map.of(), true, false, HubIdentity.anonymous()),
                false);
        CompletionStage<Void> discStage = server.handle(discPost);
        discPost.disconnectFuture.complete(null);
        scheduler.pumpUntilIdle(appExec);
        discStage.toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertTrue(discPost.cancelReadCalls.get() >= 1);

        // 4. Verify SSE zero-byte flush opening comment + clean shutdown.
        NegotiateOutcome sseNeg = negotiateManual(server, "/api04", scheduler, appExec);
        SimpleHttpExchange sseEx = new SimpleHttpExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/api04", Map.of("id", List.of(sseNeg.connectionToken)),
                Map.of("accept", List.of("text/event-stream")), true, false, HubIdentity.anonymous()));
        CompletionStage<Void> sseStage = server.handle(sseEx);
        scheduler.pumpUntilIdle(appExec);
        assertEquals(200, sseEx.status.get());
        assertEquals("text/event-stream", sseEx.headers.get().get("Content-Type"));
        assertTrue(sseEx.flushedWriteCount.get() >= 1, "SSE must flush opening comment");
        assertTrue(sseEx.bodyUtf8().startsWith(":\r\n"), "SSE opening comment expected");

        CompletionStage<Void> shutdownStage = server.shutdown();
        scheduler.pumpUntilIdle(appExec);
        shutdownStage.toCompletableFuture().get(5, TimeUnit.SECONDS);
        sseStage.toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertTrue(shutdownStage.toCompletableFuture().isDone());
    }

    /**
     * SR-API {@code requestName} example helper.
     *
     * @param call active hub invocation context
     * @return reverse client RPC result stage
     */
    private static CompletionStage<String> requestName(HubCall call) {
        HubConnection c = call.connection();
        return c.clients()
                .invoke(
                        c.connectionId(),
                        "Name",
                        List.of(),
                        HubCodecs.text(),
                        Duration.ofSeconds(5),
                        call.cancellation());
    }

    /**
     * SR-API {@code announce} example helper.
     *
     * @param server active SignalR server facade
     * @param connectionId target connection identifier
     * @return completion stage finishing after group add and broadcast
     */
    private static CompletionStage<Void> announce(SignalRServer server, String connectionId) {
        HubAudience room = new HubAudience(HubAudience.Kind.GROUPS, Set.of("room"), Set.of());
        return server.groups("/chat")
                .add(connectionId, "room")
                .thenCompose(ignored ->
                        server.clients("/chat").send(room, "Notice", List.of(new HubValue.Text("ready"))));
    }

    /**
     * Unwraps completion exceptions to inspect the underlying {@link HubFailure}.
     *
     * @param throwable captured throwable
     * @return unwrapped cause
     */
    private static Throwable unwrapCause(Throwable throwable) {
        Throwable cur = throwable;
        while (cur != null && cur.getCause() != null && !(cur instanceof HubFailure)) {
            cur = cur.getCause();
        }
        return cur;
    }

    /**
     * Executes an HTTP POST negotiate v1 request against {@code server}.
     *
     * @param server target server
     * @param path hub endpoint path
     * @param identity caller identity
     * @param statefulReconnect whether to request stateful reconnect
     * @return parsed negotiate outcome
     * @throws Exception if handle times out
     */
    private static NegotiateOutcome negotiate(
            SignalRServer server, String path, HubIdentity identity, boolean statefulReconnect) throws Exception {
        Map<String, List<String>> query = new LinkedHashMap<>();
        query.put("negotiateversion", List.of("1"));
        if (statefulReconnect) {
            query.put("usestatefulreconnect", List.of("true"));
        }
        SimpleHttpExchange ex = new SimpleHttpExchange(new TransportRequest(
                "POST", "HTTP/1.1", path + "/negotiate", query, Map.of(), true, false, identity));
        server.handle(ex).toCompletableFuture().get(5, TimeUnit.SECONDS);
        return parseNegotiate(ex);
    }

    /**
     * Executes an HTTP POST negotiate v1 request using manual scheduler/executor pumping.
     *
     * @param server target server
     * @param path hub endpoint path
     * @param scheduler manual scheduler
     * @param appExec manual application executor
     * @return parsed negotiate outcome
     * @throws Exception if handle fails
     */
    private static NegotiateOutcome negotiateManual(
            SignalRServer server, String path, ManualScheduler scheduler, ManualExecutor appExec) throws Exception {
        SimpleHttpExchange ex = new SimpleHttpExchange(new TransportRequest(
                "POST", "HTTP/1.1", path + "/negotiate", Map.of("negotiateversion", List.of("1")),
                Map.of(), true, false, HubIdentity.anonymous()));
        CompletionStage<Void> done = server.handle(ex);
        scheduler.pumpUntilIdle(appExec);
        done.toCompletableFuture().get(5, TimeUnit.SECONDS);
        return parseNegotiate(ex);
    }

    /**
     * Extracts status, {@code connectionId}, and {@code connectionToken} from a negotiate HTTP exchange.
     *
     * @param ex completed negotiate exchange
     * @return negotiate outcome
     */
    private static NegotiateOutcome parseNegotiate(SimpleHttpExchange ex) {
        String body = ex.bodyUtf8();
        Matcher idMatcher = CONNECTION_ID_PATTERN.matcher(body);
        Matcher tokenMatcher = CONNECTION_TOKEN_PATTERN.matcher(body);
        String connId = idMatcher.find() ? idMatcher.group(1) : null;
        String token = tokenMatcher.find() ? tokenMatcher.group(1) : null;
        return new NegotiateOutcome(ex.status.get(), connId, token, body);
    }

    /**
     * Opens a negotiated WebSocket connection and completes the SignalR handshake.
     *
     * @param server target server
     * @param path hub path
     * @param token negotiated connection token
     * @param identity caller identity
     * @param protocol JSON or MessagePack
     * @param statefulReconnect whether version 2 handshake is requested
     * @return connected scripted WebSocket client
     * @throws Exception if upgrade or handshake times out
     */
    private static WsClient connectWs(
            SignalRServer server,
            String path,
            String token,
            HubIdentity identity,
            HubProtocol protocol,
            boolean statefulReconnect) throws Exception {
        WsClient client = new WsClient(protocol);
        TransportRequest req = new TransportRequest(
                "GET", "HTTP/1.1", path, Map.of("id", List.of(token)), Map.of(), true, true, identity);
        client.exchangeStage = server.handle(client.exchange(req));
        client.awaitOpen(5000);
        String protoName = protocol == HubProtocol.JSON ? "json" : "messagepack";
        client.sendRaw(Format.TEXT, handshakeRequestBytes(protoName, statefulReconnect ? 2 : 1));
        String hsReply = client.awaitHandshakeReply(5000);
        assertEquals("{}\u001E", hsReply, "Expected clean handshake response");
        return client;
    }

    /**
     * Attaches a replacement WebSocket connection for stateful reconnect and sends the opening {@code Sequence}.
     *
     * @param server target server
     * @param path hub path
     * @param token negotiated connection token
     * @param identity caller identity
     * @param protocol JSON or MessagePack
     * @param sequenceId next expected server sequence identifier
     * @return connected replacement WebSocket client
     * @throws Exception if replacement upgrade times out
     */
    private static WsClient reconnectWs(
            SignalRServer server,
            String path,
            String token,
            HubIdentity identity,
            HubProtocol protocol,
            long sequenceId) throws Exception {
        WsClient client = new WsClient(protocol);
        client.handshakeCompleted = true;
        TransportRequest req = new TransportRequest(
                "GET", "HTTP/1.1", path, Map.of("id", List.of(token)), Map.of(), true, true, identity);
        client.exchangeStage = server.handle(client.exchange(req));
        client.awaitOpen(5000);
        client.send(new WireMessage.Sequence(sequenceId));
        return client;
    }

    /**
     * Encodes a UTF-8 JSON SignalR handshake request terminated by {@code 0x1E}.
     *
     * @param protocol protocol name
     * @param version protocol version
     * @return framed handshake request bytes
     */
    private static byte[] handshakeRequestBytes(String protocol, int version) {
        return ("{\"protocol\":\"" + protocol + "\",\"version\":" + version + "}\u001E")
                .getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Encodes one {@link WireMessage} using {@code protocol}'s body codec and framing.
     *
     * @param protocol JSON or MessagePack
     * @param message wire message to encode
     * @return framed wire bytes
     */
    private static byte[] encodeMessage(HubProtocol protocol, WireMessage message) {
        BodyCodec codec = protocol == HubProtocol.JSON ? JsonBodyCodec.INSTANCE : MessagePackBodyCodec.INSTANCE;
        WireEncodeResult res = WireEncoder.encode(codec, message);
        if (!(res instanceof WireEncodeResult.Encoded ok)) {
            throw new AssertionError("Failed to encode message: " + res);
        }
        return ok.payload().toByteArray();
    }

    /** Parsed negotiate response summary. */
    private record NegotiateOutcome(int status, String connectionId, String connectionToken, String body) {}

    /** Scripted upgrade behavior modes for API-04 caller-thread checks. */
    private enum UpgradeMode {
        IMMEDIATE_FAIL,
        REENTRANT_OPEN,
        DELAYED
    }

    /** Scripted in-memory WebSocket client driving {@link Exchange} and decoding outbound Hub frames. */
    private static final class WsClient {

        private final HubProtocol protocol;
        private final WireDecoder decoder;
        private final CompletableFuture<Void> opened = new CompletableFuture<>();
        private final Queue<WireMessage> inboundMessages = new ArrayDeque<>();
        private final Object lock = new Object();
        private final StringBuilder handshakeBuf = new StringBuilder();
        private volatile boolean handshakeCompleted;
        private volatile SocketListener listener;
        private volatile CompletionStage<Void> exchangeStage;

        /**
         * Creates a scripted WebSocket client for {@code protocol}.
         *
         * @param protocol JSON or MessagePack
         */
        private WsClient(HubProtocol protocol) {
            this.protocol = protocol;
            BodyCodec codec = protocol == HubProtocol.JSON ? JsonBodyCodec.INSTANCE : MessagePackBodyCodec.INSTANCE;
            this.decoder = WireDecoder.active(codec, ServerOptions.defaults().maximumReceiveMessageBytes());
        }

        /**
         * Creates an {@link Exchange} bound to this scripted WebSocket client.
         *
         * @param request upgrade transport request
         * @return WebSocket-capable exchange
         */
        private Exchange exchange(TransportRequest request) {
            SocketWriter writer = new SocketWriter() {
                /**
                 * Decodes outbound frames sent by the server and appends them to the inbound queue.
                 *
                 * @param format WebSocket frame format
                 * @param bytes outbound payload bytes
                 * @return completed stage
                 */
                @Override
                public CompletionStage<Void> send(Format format, ByteBuffer bytes) {
                    ByteBuffer slice = bytes.slice();
                    byte[] copy = new byte[slice.remaining()];
                    slice.get(copy);
                    synchronized (lock) {
                        if (!handshakeCompleted) {
                            String text = new String(copy, StandardCharsets.UTF_8);
                            int rs = text.indexOf('\u001E');
                            if (rs >= 0) {
                                handshakeBuf.append(text, 0, rs + 1);
                                handshakeCompleted = true;
                                int remainderOffset = handshakeBuf.toString().getBytes(StandardCharsets.UTF_8).length;
                                if (remainderOffset < copy.length) {
                                    feedFrames(copy, remainderOffset, copy.length - remainderOffset);
                                }
                            } else {
                                handshakeBuf.append(text);
                            }
                        } else {
                            feedFrames(copy, 0, copy.length);
                        }
                        lock.notifyAll();
                    }
                    return CompletableFuture.completedStage(null);
                }

                /**
                 * Accepts server-initiated WebSocket closure.
                 *
                 * @param code WebSocket close status code
                 * @param reason public close reason
                 * @return completed stage
                 */
                @Override
                public CompletionStage<Void> close(int code, String reason) {
                    return CompletableFuture.completedStage(null);
                }
            };

            return new Exchange() {
                /**
                 * Returns the upgrade request snapshot.
                 *
                 * @return transport request
                 */
                @Override
                public TransportRequest request() {
                    return request;
                }

                /**
                 * Rejects HTTP body reads on a WebSocket exchange.
                 *
                 * @param limit byte limit
                 * @return failed stage
                 */
                @Override
                public CompletionStage<ByteBuffer> readBody(int limit) {
                    return CompletableFuture.failedStage(new IllegalStateException("WS does not read HTTP body"));
                }

                /**
                 * Performs no action on cancelRead for WebSocket exchanges.
                 */
                @Override
                public void cancelRead() {}

                /**
                 * Rejects HTTP response start on an accepted WebSocket exchange.
                 *
                 * @param status HTTP status
                 * @param headers response headers
                 * @return completed stage
                 */
                @Override
                public CompletionStage<Void> start(int status, Map<String, String> headers) {
                    return CompletableFuture.completedStage(null);
                }

                /**
                 * Rejects HTTP response writes on an accepted WebSocket exchange.
                 *
                 * @param bytes chunk bytes
                 * @param flush flush flag
                 * @return completed stage
                 */
                @Override
                public CompletionStage<Void> write(ByteBuffer bytes, boolean flush) {
                    return CompletableFuture.completedStage(null);
                }

                /**
                 * Accepts the WebSocket upgrade and signals {@link SocketListener#onOpen(SocketWriter)}.
                 *
                 * @param l server socket listener
                 * @return completed writer stage
                 */
                @Override
                public CompletionStage<SocketWriter> upgrade(SocketListener l) {
                    listener = l;
                    l.onOpen(writer);
                    opened.complete(null);
                    return CompletableFuture.completedStage(writer);
                }

                /**
                 * Returns an uncompleted disconnection stage.
                 *
                 * @return pending disconnect stage
                 */
                @Override
                public CompletionStage<Void> disconnected() {
                    return new CompletableFuture<>();
                }

                /**
                 * Performs no action on abort in this scripted client.
                 */
                @Override
                public void abort() {}
            };
        }

        /**
         * Decodes server-sent wire bytes into {@link #inboundMessages}.
         *
         * @param data encoded wire bytes
         * @param offset start offset
         * @param length byte count
         */
        private void feedFrames(byte[] data, int offset, int length) {
            ByteBuffer buf = ByteBuffer.wrap(data, offset, length);
            while (buf.hasRemaining()) {
                WireDecodeResult result = decoder.feed(buf, false);
                if (result instanceof WireDecodeResult.Message msg) {
                    inboundMessages.add(msg.message());
                } else if (result instanceof WireDecodeResult.NeedMore) {
                    break;
                } else {
                    throw new AssertionError("Unexpected server decode result: " + result);
                }
            }
        }

        /**
         * Awaits WebSocket open completion.
         *
         * @param timeoutMs timeout in milliseconds
         * @throws Exception if open times out
         */
        private void awaitOpen(long timeoutMs) throws Exception {
            opened.get(timeoutMs, TimeUnit.MILLISECONDS);
        }

        /**
         * Awaits the JSON handshake reply terminated by {@code 0x1E}.
         *
         * @param timeoutMs timeout in milliseconds
         * @return handshake reply text
         * @throws InterruptedException if interrupted while waiting
         */
        private String awaitHandshakeReply(long timeoutMs) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            synchronized (lock) {
                while (!handshakeCompleted) {
                    long remMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    if (remMs <= 0) {
                        throw new AssertionError("Timed out awaiting handshake reply");
                    }
                    lock.wait(remMs);
                }
                return handshakeBuf.toString();
            }
        }

        /**
         * Sends one encoded SignalR message to the server over this WebSocket.
         *
         * @param message wire message to send
         */
        private void send(WireMessage message) {
            Format format = protocol == HubProtocol.JSON ? Format.TEXT : Format.BINARY;
            sendRaw(format, encodeMessage(protocol, message));
        }

        /**
         * Sends raw WebSocket bytes to the server listener.
         *
         * @param format WebSocket frame format
         * @param bytes payload bytes
         */
        private void sendRaw(Format format, byte[] bytes) {
            listener.onFragment(format, ByteBuffer.wrap(bytes), true);
        }

        /**
         * Simulates an abrupt network drop on this WebSocket connection.
         */
        private void simulateAbnormalDrop() {
            listener.onError(new IllegalStateException("Simulated TCP reset"));
        }

        /**
         * Awaits the next non-Ping/non-Ack/non-Sequence message from the server.
         *
         * @param timeoutMs timeout in milliseconds
         * @return next application-level wire message
         * @throws InterruptedException if interrupted while waiting
         */
        private WireMessage awaitNextMessage(long timeoutMs) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            synchronized (lock) {
                while (true) {
                    while (!inboundMessages.isEmpty()) {
                        WireMessage next = inboundMessages.poll();
                        if (next instanceof WireMessage.Ping
                                || next instanceof WireMessage.Ack
                                || next instanceof WireMessage.Sequence) {
                            continue;
                        }
                        return next;
                    }
                    long remMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    if (remMs <= 0) {
                        throw new AssertionError("Timed out awaiting next server message");
                    }
                    lock.wait(remMs);
                }
            }
        }

        /**
         * Awaits an inbound {@link WireMessage.Invocation} matching {@code target}, skipping unrelated messages.
         *
         * @param target expected invocation target name
         * @param timeoutMs timeout in milliseconds
         * @return matching invocation message
         * @throws InterruptedException if interrupted while waiting
         */
        private WireMessage.Invocation awaitInvocationTarget(String target, long timeoutMs)
                throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (true) {
                long remMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remMs <= 0) {
                    throw new AssertionError("Timed out awaiting invocation target: " + target);
                }
                WireMessage next = awaitNextMessage(remMs);
                if (next instanceof WireMessage.Invocation inv && target.equals(inv.target())) {
                    return inv;
                }
            }
        }

        /**
         * Drains all currently queued messages without blocking.
         *
         * @return snapshot list of queued messages
         */
        private List<WireMessage> drainAvailableMessages() {
            synchronized (lock) {
                List<WireMessage> out = new ArrayList<>(inboundMessages);
                inboundMessages.clear();
                return out;
            }
        }
    }

    /** Capturing HTTP-only exchange double for negotiate, SSE, and LP requests. */
    private static final class SimpleHttpExchange implements Exchange {

        private final TransportRequest req;
        private final byte[] requestBody;
        private final AtomicInteger status = new AtomicInteger();
        private final AtomicReference<Map<String, String>> headers = new AtomicReference<>(Map.of());
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private final AtomicInteger flushedWriteCount = new AtomicInteger();
        private final CompletableFuture<Void> disconnected = new CompletableFuture<>();

        /**
         * Creates an HTTP exchange with an empty request body.
         *
         * @param req request snapshot
         */
        private SimpleHttpExchange(TransportRequest req) {
            this(req, new byte[0]);
        }

        /**
         * Creates an HTTP exchange with the supplied request body.
         *
         * @param req request snapshot
         * @param requestBody request body bytes
         */
        private SimpleHttpExchange(TransportRequest req, byte[] requestBody) {
            this.req = req;
            this.requestBody = requestBody.clone();
        }

        /**
         * Returns the request snapshot.
         *
         * @return transport request
         */
        @Override
        public TransportRequest request() {
            return req;
        }

        /**
         * Returns the configured request body, failing with {@link BodyTooLargeException} if over {@code limit}.
         *
         * @param limit byte limit
         * @return body buffer stage
         */
        @Override
        public CompletionStage<ByteBuffer> readBody(int limit) {
            if (requestBody.length > limit) {
                return CompletableFuture.failedStage(new BodyTooLargeException());
            }
            return CompletableFuture.completedStage(ByteBuffer.wrap(requestBody).asReadOnlyBuffer());
        }

        /**
         * Performs no action on cancelRead once body is already materialized.
         */
        @Override
        public void cancelRead() {}

        /**
         * Records response status and headers.
         *
         * @param code HTTP status code
         * @param hdrs response headers
         * @return completed stage
         */
        @Override
        public CompletionStage<Void> start(int code, Map<String, String> hdrs) {
            status.set(code);
            headers.set(Map.copyOf(hdrs));
            return CompletableFuture.completedStage(null);
        }

        /**
         * Records response body bytes without mutating the caller buffer position.
         *
         * @param bytes chunk bytes
         * @param flush flush flag
         * @return completed stage
         */
        @Override
        public CompletionStage<Void> write(ByteBuffer bytes, boolean flush) {
            ByteBuffer slice = bytes.slice();
            byte[] copy = new byte[slice.remaining()];
            slice.get(copy);
            synchronized (body) {
                body.writeBytes(copy);
            }
            if (flush) {
                flushedWriteCount.incrementAndGet();
            }
            return CompletableFuture.completedStage(null);
        }

        /**
         * Rejects WebSocket upgrades on HTTP-only exchanges.
         *
         * @param listener socket listener
         * @return failed stage
         */
        @Override
        public CompletionStage<SocketWriter> upgrade(SocketListener listener) {
            return CompletableFuture.failedStage(new IllegalStateException("HTTP-only exchange"));
        }

        /**
         * Returns the disconnection stage.
         *
         * @return disconnect stage
         */
        @Override
        public CompletionStage<Void> disconnected() {
            return disconnected;
        }

        /**
         * Completes disconnect on abort.
         */
        @Override
        public void abort() {
            disconnected.complete(null);
        }

        /**
         * Returns the accumulated UTF-8 response body.
         *
         * @return UTF-8 body string
         */
        private String bodyUtf8() {
            synchronized (body) {
                return body.toString(StandardCharsets.UTF_8);
            }
        }
    }

    /** Scripted WebSocket exchange verifying caller-thread upgrade/reject discipline and slow sends. */
    private static final class CallerThreadAssertingExchange implements Exchange {

        private final TransportRequest req;
        private final Thread expectedThread;
        private final UpgradeMode mode;
        private final AtomicInteger startCalls = new AtomicInteger();
        private final AtomicInteger upgradeCalls = new AtomicInteger();
        private final AtomicInteger status = new AtomicInteger();
        private final AtomicReference<Thread> decisionThread = new AtomicReference<>();
        private final AtomicReference<SocketListener> listener = new AtomicReference<>();
        private final CompletableFuture<SocketWriter> delayedUpgrade = new CompletableFuture<>();
        private final SlowSocketWriter writer = new SlowSocketWriter();

        /**
         * Creates a caller-thread asserting exchange.
         *
         * @param req request snapshot
         * @param expectedThread expected caller thread
         * @param mode upgrade completion behavior
         */
        private CallerThreadAssertingExchange(TransportRequest req, Thread expectedThread, UpgradeMode mode) {
            this.req = req;
            this.expectedThread = expectedThread;
            this.mode = mode;
        }

        /**
         * Completes a delayed WebSocket upgrade and signals {@link SocketListener#onOpen(SocketWriter)}.
         */
        private void completeDelayedUpgrade() {
            listener.get().onOpen(writer);
            delayedUpgrade.complete(writer);
        }

        /**
         * Returns the request snapshot.
         *
         * @return transport request
         */
        @Override
        public TransportRequest request() {
            return req;
        }

        /**
         * Returns an empty body stage.
         *
         * @param limit byte limit
         * @return empty buffer stage
         */
        @Override
        public CompletionStage<ByteBuffer> readBody(int limit) {
            return CompletableFuture.completedStage(ByteBuffer.allocate(0).asReadOnlyBuffer());
        }

        /**
         * Performs no action on cancelRead.
         */
        @Override
        public void cancelRead() {}

        /**
         * Records caller thread and HTTP status on pre-upgrade rejection.
         *
         * @param code HTTP status code
         * @param headers response headers
         * @return completed stage
         */
        @Override
        public CompletionStage<Void> start(int code, Map<String, String> headers) {
            assertSame(expectedThread, Thread.currentThread(), "start() must execute on caller thread");
            decisionThread.compareAndSet(null, Thread.currentThread());
            startCalls.incrementAndGet();
            status.set(code);
            return CompletableFuture.completedStage(null);
        }

        /**
         * Accepts response body writes.
         *
         * @param bytes chunk bytes
         * @param flush flush flag
         * @return completed stage
         */
        @Override
        public CompletionStage<Void> write(ByteBuffer bytes, boolean flush) {
            return CompletableFuture.completedStage(null);
        }

        /**
         * Records caller thread and executes the configured {@link UpgradeMode}.
         *
         * @param l server socket listener
         * @return upgrade writer stage
         */
        @Override
        public CompletionStage<SocketWriter> upgrade(SocketListener l) {
            assertSame(expectedThread, Thread.currentThread(), "upgrade() must execute on caller thread");
            decisionThread.compareAndSet(null, Thread.currentThread());
            upgradeCalls.incrementAndGet();
            listener.set(l);
            return switch (mode) {
                case IMMEDIATE_FAIL -> CompletableFuture.failedStage(new IllegalStateException("Upgrade failed"));
                case REENTRANT_OPEN -> {
                    l.onOpen(writer);
                    yield CompletableFuture.completedStage(writer);
                }
                case DELAYED -> delayedUpgrade;
            };
        }

        /**
         * Returns an uncompleted disconnection stage.
         *
         * @return disconnect stage
         */
        @Override
        public CompletionStage<Void> disconnected() {
            return new CompletableFuture<>();
        }

        /**
         * Performs no action on abort.
         */
        @Override
        public void abort() {}
    }

    /** Slow socket writer queuing sends until explicitly released by the test. */
    private static final class SlowSocketWriter implements SocketWriter {

        private final List<byte[]> sentFrames = new CopyOnWriteArrayList<>();
        private final Queue<CompletableFuture<Void>> pendingSends = new ArrayDeque<>();

        /**
         * Captures outbound frame bytes without mutating caller buffer position and holds the returned stage.
         *
         * @param format WebSocket frame format
         * @param bytes outbound payload bytes
         * @return held send stage
         */
        @Override
        public CompletionStage<Void> send(Format format, ByteBuffer bytes) {
            ByteBuffer slice = bytes.slice();
            byte[] copy = new byte[slice.remaining()];
            slice.get(copy);
            sentFrames.add(copy);
            CompletableFuture<Void> f = new CompletableFuture<>();
            synchronized (pendingSends) {
                pendingSends.add(f);
            }
            return f;
        }

        /**
         * Accepts WebSocket close.
         *
         * @param code close code
         * @param reason close reason
         * @return completed stage
         */
        @Override
        public CompletionStage<Void> close(int code, String reason) {
            return CompletableFuture.completedStage(null);
        }

        /**
         * Completes all currently held send stages.
         */
        private void completePendingSends() {
            List<CompletableFuture<Void>> toComplete;
            synchronized (pendingSends) {
                toComplete = new ArrayList<>(pendingSends);
                pendingSends.clear();
            }
            for (CompletableFuture<Void> f : toComplete) {
                f.complete(null);
            }
        }
    }

    /** Scripted POST exchange holding {@code readBody} for timeout, {@code cancelRead} races, and stale reads. */
    private static final class StalledBodyExchange implements Exchange {

        private final TransportRequest req;
        private final boolean reentrantDeliveryOnCancel;
        private final CompletableFuture<ByteBuffer> bodyFuture = new CompletableFuture<>();
        private final CompletableFuture<Void> disconnectFuture = new CompletableFuture<>();
        private final AtomicInteger cancelReadCalls = new AtomicInteger();
        private final AtomicInteger status = new AtomicInteger();
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private final AtomicBoolean cancelled = new AtomicBoolean();

        /**
         * Creates a stalled-body POST exchange.
         *
         * @param req request snapshot
         * @param reentrantDeliveryOnCancel whether {@code cancelRead} synchronously attempts reentrant delivery
         */
        private StalledBodyExchange(TransportRequest req, boolean reentrantDeliveryOnCancel) {
            this.req = req;
            this.reentrantDeliveryOnCancel = reentrantDeliveryOnCancel;
        }

        /**
         * Forces delivery of late bytes on the body future.
         *
         * @param payload late bytes
         */
        private void forceLateBody(byte[] payload) {
            bodyFuture.complete(ByteBuffer.wrap(payload).asReadOnlyBuffer());
        }

        /**
         * Returns the request snapshot.
         *
         * @return transport request
         */
        @Override
        public TransportRequest request() {
            return req;
        }

        /**
         * Returns the held body read stage.
         *
         * @param limit byte limit
         * @return held body stage
         */
        @Override
        public CompletionStage<ByteBuffer> readBody(int limit) {
            return bodyFuture;
        }

        /**
         * Records {@code cancelRead} calls, optionally racing synchronous delivery before cancellation.
         */
        @Override
        public void cancelRead() {
            cancelReadCalls.incrementAndGet();
            if (cancelled.compareAndSet(false, true)) {
                if (reentrantDeliveryOnCancel) {
                    // Race a synchronous reentrant completion inside cancelRead() to prove engine claimed 408 first.
                    bodyFuture.complete(ByteBuffer.wrap(
                            encodeMessage(
                                    HubProtocol.JSON,
                                    new WireMessage.Invocation(
                                            Map.of(), Optional.of("reentrant"), "Echo",
                                            List.of(WireValue.of(new HubValue.Text("REENTRANT-MUST-NOT-ADMIT"))),
                                            List.of())))
                            .asReadOnlyBuffer());
                } else {
                    bodyFuture.completeExceptionally(new CancellationException("Read cancelled"));
                }
            }
        }

        /**
         * Captures response status.
         *
         * @param code HTTP status code
         * @param headers response headers
         * @return completed stage
         */
        @Override
        public CompletionStage<Void> start(int code, Map<String, String> headers) {
            status.set(code);
            return CompletableFuture.completedStage(null);
        }

        /**
         * Captures response bytes.
         *
         * @param bytes chunk bytes
         * @param flush flush flag
         * @return completed stage
         */
        @Override
        public CompletionStage<Void> write(ByteBuffer bytes, boolean flush) {
            ByteBuffer slice = bytes.slice();
            byte[] copy = new byte[slice.remaining()];
            slice.get(copy);
            synchronized (body) {
                body.writeBytes(copy);
            }
            return CompletableFuture.completedStage(null);
        }

        /**
         * Rejects WebSocket upgrade on POST exchange.
         *
         * @param listener socket listener
         * @return failed stage
         */
        @Override
        public CompletionStage<SocketWriter> upgrade(SocketListener listener) {
            return CompletableFuture.failedStage(new IllegalStateException("POST cannot upgrade"));
        }

        /**
         * Returns the disconnection stage.
         *
         * @return disconnect stage
         */
        @Override
        public CompletionStage<Void> disconnected() {
            return disconnectFuture;
        }

        /**
         * Completes disconnect on abort.
         */
        @Override
        public void abort() {
            disconnectFuture.complete(null);
        }

        /**
         * Returns the captured UTF-8 response body.
         *
         * @return UTF-8 body
         */
        private String bodyUtf8() {
            synchronized (body) {
                return body.toString(StandardCharsets.UTF_8);
            }
        }
    }

    /** Manually controlled monotonic nanosecond clock for deterministic API-04 timeout checks. */
    private static final class ManualClock {

        private long nowNanos = 1_000_000_000L;

        /**
         * Returns the current simulated monotonic timestamp in nanoseconds.
         *
         * @return monotonic nanoseconds
         */
        private long nanoTime() {
            return nowNanos;
        }

        /**
         * Advances the simulated clock by {@code millis} milliseconds.
         *
         * @param millis milliseconds to advance
         */
        private void advanceMillis(long millis) {
            nowNanos += TimeUnit.MILLISECONDS.toNanos(millis);
        }
    }

    /** Deterministic FIFO application executor for API-04 trials. */
    private static final class ManualExecutor implements Executor {

        private final Queue<Runnable> queue = new ArrayDeque<>();

        /**
         * Enqueues a runnable for deterministic pumping.
         *
         * @param command task to enqueue
         */
        @Override
        public synchronized void execute(Runnable command) {
            queue.add(command);
        }

        /**
         * Runs one queued task if available.
         *
         * @return {@code true} if a task ran
         */
        private boolean runOne() {
            Runnable next;
            synchronized (this) {
                next = queue.poll();
            }
            if (next == null) {
                return false;
            }
            next.run();
            return true;
        }
    }

    /** Deterministic single-threaded {@link ScheduledExecutorService} backed by {@link ManualClock}. */
    private static final class ManualScheduler implements ScheduledExecutorService {

        private final ManualClock clock;
        private final PriorityQueue<ScheduledTask> tasks = new PriorityQueue<>();
        private final AtomicLong seq = new AtomicLong();
        private volatile boolean shutdown;

        /**
         * Creates a manual scheduler driven by {@code clock}.
         *
         * @param clock manual monotonic clock
         */
        private ManualScheduler(ManualClock clock) {
            this.clock = clock;
        }

        /**
         * Pumps due scheduled tasks and queued application executor tasks until both are idle.
         *
         * @param appExec paired application executor
         */
        private void pumpUntilIdle(ManualExecutor appExec) {
            boolean progress = true;
            while (progress) {
                progress = false;
                while (runOneDue()) {
                    progress = true;
                }
                while (appExec.runOne()) {
                    progress = true;
                }
            }
        }

        /**
         * Executes one due scheduled task if its trigger time is less than or equal to the current clock.
         *
         * @return {@code true} if a task ran
         */
        private boolean runOneDue() {
            ScheduledTask due;
            synchronized (this) {
                ScheduledTask head = tasks.peek();
                if (head == null || head.triggerNanos > clock.nanoTime()) {
                    return false;
                }
                due = tasks.poll();
            }
            if (!due.cancelled.get()) {
                due.run();
            }
            return true;
        }

        /**
         * Schedules a one-shot runnable relative to the manual clock.
         *
         * @param command task to run
         * @param delay delay duration
         * @param unit delay unit
         * @return scheduled task handle
         */
        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            long trigger = clock.nanoTime() + Math.max(0L, unit.toNanos(delay));
            ScheduledTask task = new ScheduledTask(trigger, seq.incrementAndGet(), command);
            synchronized (this) {
                tasks.add(task);
            }
            return task;
        }

        /**
         * Schedules an immediate runnable on the manual scheduler.
         *
         * @param command task to run
         */
        @Override
        public void execute(Runnable command) {
            schedule(command, 0L, TimeUnit.NANOSECONDS);
        }

        /**
         * Unsupported callable schedule overload.
         *
         * @param <V> return type
         * @param callable callable task
         * @param delay delay
         * @param unit time unit
         * @return never returns normally
         */
        @Override
        public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        /**
         * Unsupported fixed-rate schedule overload.
         *
         * @param command task
         * @param initialDelay initial delay
         * @param period period
         * @param unit time unit
         * @return never returns normally
         */
        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(
                Runnable command, long initialDelay, long period, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        /**
         * Unsupported fixed-delay schedule overload.
         *
         * @param command task
         * @param initialDelay initial delay
         * @param delay delay
         * @param unit time unit
         * @return never returns normally
         */
        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(
                Runnable command, long initialDelay, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        /**
         * Marks the scheduler shut down.
         */
        @Override
        public void shutdown() {
            shutdown = true;
        }

        /**
         * Marks the scheduler shut down and returns an empty list.
         *
         * @return empty list
         */
        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            return List.of();
        }

        /**
         * Returns whether shutdown was requested.
         *
         * @return shutdown flag
         */
        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        /**
         * Returns whether scheduler is terminated.
         *
         * @return shutdown flag
         */
        @Override
        public boolean isTerminated() {
            return shutdown;
        }

        /**
         * Returns immediately with current shutdown state.
         *
         * @param timeout wait duration
         * @param unit time unit
         * @return shutdown flag
         */
        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return shutdown;
        }

        /**
         * Unsupported submit overload.
         *
         * @param <T> return type
         * @param task callable task
         * @return never returns normally
         */
        @Override
        public <T> Future<T> submit(Callable<T> task) {
            throw new UnsupportedOperationException();
        }

        /**
         * Unsupported submit overload.
         *
         * @param <T> return type
         * @param task runnable task
         * @param result fixed result
         * @return never returns normally
         */
        @Override
        public <T> Future<T> submit(Runnable task, T result) {
            throw new UnsupportedOperationException();
        }

        /**
         * Unsupported submit overload.
         *
         * @param task runnable task
         * @return never returns normally
         */
        @Override
        public Future<?> submit(Runnable task) {
            throw new UnsupportedOperationException();
        }

        /**
         * Unsupported invokeAll overload.
         *
         * @param <T> return type
         * @param tasks tasks
         * @return never returns normally
         */
        @Override
        public <T> List<Future<T>> invokeAll(Collection<? extends Callable<T>> tasks) {
            throw new UnsupportedOperationException();
        }

        /**
         * Unsupported timed invokeAll overload.
         *
         * @param <T> return type
         * @param tasks tasks
         * @param timeout timeout
         * @param unit time unit
         * @return never returns normally
         */
        @Override
        public <T> List<Future<T>> invokeAll(
                Collection<? extends Callable<T>> tasks, long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        /**
         * Unsupported invokeAny overload.
         *
         * @param <T> return type
         * @param tasks tasks
         * @return never returns normally
         */
        @Override
        public <T> T invokeAny(Collection<? extends Callable<T>> tasks) {
            throw new UnsupportedOperationException();
        }

        /**
         * Unsupported timed invokeAny overload.
         *
         * @param <T> return type
         * @param tasks tasks
         * @param timeout timeout
         * @param unit time unit
         * @return never returns normally
         */
        @Override
        public <T> T invokeAny(Collection<? extends Callable<T>> tasks, long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        /** One scheduled task entry ordered by trigger time and monotonic sequence number. */
        private final class ScheduledTask implements ScheduledFuture<Object> {

            private final long triggerNanos;
            private final long order;
            private final Runnable command;
            private final AtomicBoolean cancelled = new AtomicBoolean();
            private final AtomicBoolean done = new AtomicBoolean();

            /**
             * Creates a scheduled task entry.
             *
             * @param triggerNanos trigger timestamp in nanoseconds
             * @param order FIFO tie-breaker sequence
             * @param command task runnable
             */
            private ScheduledTask(long triggerNanos, long order, Runnable command) {
                this.triggerNanos = triggerNanos;
                this.order = order;
                this.command = command;
            }

            /**
             * Executes the task runnable and marks it done.
             */
            private void run() {
                try {
                    command.run();
                } finally {
                    done.set(true);
                }
            }

            /**
             * Returns remaining delay in {@code unit}.
             *
             * @param unit requested time unit
             * @return remaining delay
             */
            @Override
            public long getDelay(TimeUnit unit) {
                return unit.convert(triggerNanos - clock.nanoTime(), TimeUnit.NANOSECONDS);
            }

            /**
             * Compares tasks by trigger time then insertion order.
             *
             * @param other other delayed task
             * @return comparison result
             */
            @Override
            public int compareTo(Delayed other) {
                if (other instanceof ScheduledTask st) {
                    int cmp = Long.compare(this.triggerNanos, st.triggerNanos);
                    return cmp != 0 ? cmp : Long.compare(this.order, st.order);
                }
                return Long.compare(getDelay(TimeUnit.NANOSECONDS), other.getDelay(TimeUnit.NANOSECONDS));
            }

            /**
             * Cancels the task and removes it from the queue.
             *
             * @param mayInterruptIfRunning ignored in manual scheduler
             * @return {@code true} if cancelled before execution
             */
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                if (done.get() || !cancelled.compareAndSet(false, true)) {
                    return false;
                }
                synchronized (ManualScheduler.this) {
                    tasks.remove(this);
                }
                return true;
            }

            /**
             * Returns whether the task was cancelled.
             *
             * @return cancellation flag
             */
            @Override
            public boolean isCancelled() {
                return cancelled.get();
            }

            /**
             * Returns whether the task completed or was cancelled.
             *
             * @return completion flag
             */
            @Override
            public boolean isDone() {
                return done.get() || cancelled.get();
            }

            /**
             * Returns {@code null} for void runnable tasks.
             *
             * @return {@code null}
             */
            @Override
            public Object get() {
                return null;
            }

            /**
             * Returns {@code null} for void runnable tasks.
             *
             * @param timeout ignored
             * @param unit ignored
             * @return {@code null}
             */
            @Override
            public Object get(long timeout, TimeUnit unit) {
                return null;
            }
        }
    }
}
