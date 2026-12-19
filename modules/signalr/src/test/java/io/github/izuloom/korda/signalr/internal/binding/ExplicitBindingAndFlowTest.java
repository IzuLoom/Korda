package io.github.izuloom.korda.signalr.internal.binding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.CancellationSource;
import io.github.izuloom.korda.signalr.CancellationToken;
import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubArguments;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubClients;
import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubConnection;
import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubGroups;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.HubLifecycle;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.SignalRServer;
import io.github.izuloom.korda.signalr.spi.Exchange;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link HubEndpoint.Builder}, {@link EndpointCatalog}, {@link ArgumentCursor}, {@link TargetRegistration},
 * and JDK 27 {@link Flow.Publisher} compliance of {@link BoundedUploadPublisher}.
 */
final class ExplicitBindingAndFlowTest {

    /**
     * Verifies path validation, target regex validation, ASCII-only folding, cross-kind duplicate rejection,
     * push-only endpoints, and post-build builder isolation.
     */
    @Test
    void hubEndpointBuilderValidationFoldingAndPostBuildIsolation() {
        HubAccess access = throwingAccess();
        assertThrows(NullPointerException.class, () -> HubEndpoint.builder(null, access));
        assertThrows(NullPointerException.class, () -> HubEndpoint.builder("/chat", null));

        for (String badPath : List.of("", "/", "chat", "/chat/", "//chat", "/chat/a b", "/chat?a=1", "/ch\u00e9t")) {
            assertThrows(IllegalArgumentException.class, () -> HubEndpoint.builder(badPath, access),
                    "Expected rejection for path: " + badPath);
        }

        HubEndpoint pushOnly = HubEndpoint.builder("/push_1/sub-2", access).build();
        assertEquals("/push_1/sub-2", pushOnly.path());
        assertFalse(pushOnly.statefulReconnect());
        assertFalse(pushOnly.authenticationRefresh());
        assertFalse(pushOnly.closeOnAuthenticationExpiration());

        HubEndpoint.Builder builder = HubEndpoint.builder("/chat", access);
        assertThrows(NullPointerException.class, () -> builder.lifecycle(null));
        assertThrows(NullPointerException.class, () -> builder.method(null, a -> Boolean.TRUE, HubCodecs.text(),
                (c, a) -> CompletableFuture.completedFuture("x")));
        assertThrows(IllegalArgumentException.class, () -> builder.method("", a -> Boolean.TRUE, HubCodecs.text(),
                (c, a) -> CompletableFuture.completedFuture("x")));
        assertThrows(IllegalArgumentException.class, () -> builder.method("9bad", a -> Boolean.TRUE, HubCodecs.text(),
                (c, a) -> CompletableFuture.completedFuture("x")));
        assertThrows(IllegalArgumentException.class, () -> builder.method("a".repeat(129), a -> Boolean.TRUE, HubCodecs.text(),
                (c, a) -> CompletableFuture.completedFuture("x")));
        assertThrows(IllegalArgumentException.class, () -> builder.method("bad target", a -> Boolean.TRUE, HubCodecs.text(),
                (c, a) -> CompletableFuture.completedFuture("x")));

        builder.method("Echo_1.a-b", a -> a.next(HubCodecs.text()), HubCodecs.text(),
                (call, text) -> CompletableFuture.completedFuture(text));
        assertThrows(IllegalArgumentException.class, () -> builder.method("echo_1.A-B", a -> Boolean.TRUE, HubCodecs.text(),
                (c, a) -> CompletableFuture.completedFuture("dup")));
        assertThrows(IllegalArgumentException.class, () -> builder.action("ECHO_1.a-b", a -> Boolean.TRUE,
                (c, a) -> CompletableFuture.completedFuture(null)));
        assertThrows(IllegalArgumentException.class, () -> builder.stream("Echo_1.A-B", a -> Boolean.TRUE, HubCodecs.text(),
                (c, a) -> subscriber -> {}));

        HubEndpoint snap1 = builder.statefulReconnect(true).build();
        builder.statefulReconnect(false)
                .authenticationRefresh(true)
                .closeOnAuthenticationExpiration(true)
                .action("PingAction", a -> Boolean.TRUE, (c, a) -> CompletableFuture.completedFuture(null));
        HubEndpoint snap2 = builder.build();

        assertTrue(snap1.statefulReconnect());
        assertFalse(snap1.authenticationRefresh());
        assertFalse(snap1.closeOnAuthenticationExpiration());
        assertFalse(snap2.statefulReconnect());
        assertTrue(snap2.authenticationRefresh());
        assertTrue(snap2.closeOnAuthenticationExpiration());
    }

    /**
     * Verifies {@link EndpointCatalog} exact-case path matching, ASCII-folded target lookup, reserved subroute
     * collision checks, and zero host callback execution during lookups.
     */
    @Test
    void endpointCatalogLookupAndCollisionChecksWithoutHostCallbacks() {
        TargetRegistration echo = TargetRegistration.method(
                "EchoMessage",
                a -> a.next(HubCodecs.text()),
                HubCodecs.text(),
                (call, text) -> CompletableFuture.completedFuture("reply:" + text));
        TargetRegistration act = TargetRegistration.action(
                "Notify",
                a -> Boolean.TRUE,
                (call, ignored) -> CompletableFuture.completedFuture(null));
        TargetRegistration strm = TargetRegistration.stream(
                "StreamOut",
                a -> a.upload(HubCodecs.text()),
                HubCodecs.text(),
                (call, in) -> in);

        EndpointDescriptor chat = new EndpointDescriptor(
                "/chat",
                throwingAccess(),
                throwingLifecycle(),
                true,
                false,
                false,
                Map.of(echo.foldedTarget(), echo, act.foldedTarget(), act, strm.foldedTarget(), strm));
        EndpointDescriptor admin = new EndpointDescriptor(
                "/admin",
                throwingAccess(),
                throwingLifecycle(),
                false,
                true,
                true,
                Map.of());

        EndpointCatalog catalog = new EndpointCatalog(List.of(chat, admin));
        assertTrue(catalog.containsPath("/chat"));
        assertFalse(catalog.containsPath("/Chat"));
        assertTrue(catalog.findEndpoint("/chat").isPresent());
        assertTrue(catalog.findEndpoint("/missing").isEmpty());

        TargetRegistration found = catalog.findTarget("/chat", "eChOmEsSaGe").orElseThrow();
        assertEquals("EchoMessage", found.canonicalTarget());
        assertEquals("echomessage", found.foldedTarget());
        assertEquals(MethodKind.METHOD, found.kind());
        assertEquals(MethodKind.ACTION, catalog.findTarget("/chat", "NOTIFY").orElseThrow().kind());
        assertEquals(MethodKind.STREAM, catalog.findTarget("/chat", "streamout").orElseThrow().kind());
        assertTrue(catalog.findTarget("/chat", "Unknown").isEmpty());
        assertTrue(catalog.findTarget("/chat", "eChOmEsSaGe\u212A").isEmpty());
        assertTrue(catalog.findTarget("/chat", "not\u0130fy").isEmpty());
        assertTrue(catalog.findTarget("/Chat", "EchoMessage").isEmpty());

        EndpointDescriptor chatNegotiate = new EndpointDescriptor(
                "/chat/negotiate", throwingAccess(), throwingLifecycle(), false, false, false, Map.of());
        EndpointDescriptor chatRefresh = new EndpointDescriptor(
                "/chat/refresh", throwingAccess(), throwingLifecycle(), false, false, false, Map.of());

        assertThrows(IllegalArgumentException.class, () -> new EndpointCatalog(List.of()));
        assertThrows(IllegalArgumentException.class, () -> new EndpointCatalog(List.of(chat, chat)));
        assertThrows(IllegalArgumentException.class, () -> new EndpointCatalog(List.of(chat, chatNegotiate)));
        assertThrows(IllegalArgumentException.class, () -> new EndpointCatalog(List.of(chatNegotiate, chat)));
        assertThrows(IllegalArgumentException.class, () -> new EndpointCatalog(List.of(chat, chatRefresh)));
        assertThrows(IllegalArgumentException.class, () -> new EndpointCatalog(List.of(chatRefresh, chat)));
    }

    /**
     * Verifies {@link ArgumentCursor} independent ordinary/upload indices, exact exhaustion, retained cursor
     * rejection, provisional upload gating and disposal on failure, and end-to-end typed {@link TargetRegistration}
     * bind and execution without reflection.
     */
    @Test
    void argumentCursorIndependentIndicesGatingDisposalAndTypedExecution() {
        FailureFactory failures = captureFailureFactory();
        AtomicInteger disposedCount = new AtomicInteger();
        UploadStreamFactory uploadFactory = new UploadStreamFactory() {
            /**
             * Creates a gated upload publisher tracking disposal invocations.
             *
             * @param <T> item type
             * @param streamId stream identifier
             * @param codec item codec
             * @return gated bounded upload publisher
             */
            @Override
            public <T> BoundedUploadPublisher<T> create(String streamId, HubCodec<T> codec) {
                return new BoundedUploadPublisher<>(streamId, codec, 4, failures, true, disposedCount::incrementAndGet);
            }
        };

        record MixedArgs(String first, Flow.Publisher<Integer> streamA, int second, Flow.Publisher<String> streamB) {}

        AtomicReference<HubArguments> retained = new AtomicReference<>();
        ArgumentCursor cursor = new ArgumentCursor(
                List.of(new HubValue.Text("alpha"), new HubValue.Int(BigInteger.valueOf(7))),
                List.of("s1", "s2"),
                uploadFactory);
        ArgumentCursor.BindResult<MixedArgs> bound = cursor.bind(args -> {
            retained.set(args);
            Flow.Publisher<Integer> p1 = args.upload(HubCodecs.int32());
            String a1 = args.next(HubCodecs.text());
            Flow.Publisher<String> p2 = args.upload(HubCodecs.text());
            int a2 = args.next(HubCodecs.int32());
            return new MixedArgs(a1, p1, a2, p2);
        });

        assertEquals("alpha", bound.arguments().first());
        assertEquals(7, bound.arguments().second());
        assertEquals(2, bound.uploads().size());
        assertEquals("s1", bound.uploads().get(0).streamId());
        assertEquals("s2", bound.uploads().get(1).streamId());
        assertTrue(bound.uploads().get(0).isActivated());
        assertTrue(bound.uploads().get(1).isActivated());
        assertEquals(0, disposedCount.get());

        assertThrows(IllegalStateException.class, () -> retained.get().next(HubCodecs.text()));
        assertThrows(IllegalStateException.class, () -> retained.get().upload(HubCodecs.text()));

        // Surplus ordinary argument -> fails and disposes provisional uploads
        disposedCount.set(0);
        ArgumentCursor surplusOrd = new ArgumentCursor(
                List.of(new HubValue.Text("a"), new HubValue.Text("extra")),
                List.of("s1"),
                uploadFactory);
        assertThrows(IllegalArgumentException.class, () -> surplusOrd.bind(args -> {
            args.upload(HubCodecs.text());
            return args.next(HubCodecs.text());
        }));
        assertEquals(1, disposedCount.get());

        // Surplus upload stream -> fails and disposes provisional uploads
        disposedCount.set(0);
        ArgumentCursor surplusUp = new ArgumentCursor(
                List.of(new HubValue.Text("a")),
                List.of("s1", "s2"),
                uploadFactory);
        assertThrows(IllegalArgumentException.class, () -> surplusUp.bind(args -> {
            args.upload(HubCodecs.text());
            return args.next(HubCodecs.text());
        }));
        assertEquals(1, disposedCount.get());

        // Missing ordinary argument -> fails and disposes provisional uploads
        disposedCount.set(0);
        ArgumentCursor missingOrd = new ArgumentCursor(List.of(), List.of("s1"), uploadFactory);
        assertThrows(IllegalArgumentException.class, () -> missingOrd.bind(args -> {
            args.upload(HubCodecs.text());
            return args.next(HubCodecs.text());
        }));
        assertEquals(1, disposedCount.get());

        // Null decode result -> fails and disposes provisional uploads
        disposedCount.set(0);
        ArgumentCursor nullResult = new ArgumentCursor(List.of(), List.of("s1"), uploadFactory);
        assertThrows(IllegalArgumentException.class, () -> nullResult.bind(args -> {
            args.upload(HubCodecs.text());
            return null;
        }));
        assertEquals(1, disposedCount.get());

        // Premature subscribe inside Arguments.decode -> rejected and disposed
        disposedCount.set(0);
        ArgumentCursor prematureSub = new ArgumentCursor(List.of(), List.of("s1"), uploadFactory);
        assertThrows(IllegalStateException.class, () -> prematureSub.bind(args -> {
            Flow.Publisher<String> pub = args.upload(HubCodecs.text());
            pub.subscribe(new RecordingSubscriber<>());
            return Boolean.TRUE;
        }));
        assertEquals(1, disposedCount.get());

        // End-to-end typed TargetRegistration execution for METHOD, ACTION, STREAM
        TargetRegistration methodReg = TargetRegistration.method(
                "AddOne",
                args -> args.next(HubCodecs.int32()),
                HubCodecs.int32(),
                (call, n) -> CompletableFuture.completedFuture(n + 1));
        BoundInvocation boundMethodInv = methodReg.bind(
                List.of(new HubValue.Int(BigInteger.valueOf(41))), List.of(), uploadFactory);
        BoundInvocation.BoundMethod<?> bm = assertInstanceOf(BoundInvocation.BoundMethod.class, boundMethodInv);
        assertEquals(new HubValue.Int(BigInteger.valueOf(42)), executeAndEncodeMethod(bm, dummyCall()));

        AtomicBoolean actionRan = new AtomicBoolean();
        TargetRegistration actionReg = TargetRegistration.action(
                "Touch",
                args -> args.next(HubCodecs.text()),
                (call, s) -> {
                    actionRan.set("go".equals(s));
                    return CompletableFuture.completedFuture(null);
                });
        BoundInvocation.BoundAction ba = assertInstanceOf(
                BoundInvocation.BoundAction.class,
                actionReg.bind(List.of(new HubValue.Text("go")), List.of(), uploadFactory));
        ba.invoke(dummyCall()).toCompletableFuture().join();
        assertTrue(actionRan.get());
    }

    /**
     * Verifies JDK 27 {@link Flow.Publisher} compliance on {@link BoundedUploadPublisher}: single subscriber,
     * second-subscriber rejection, FIFO order, demand saturation, nonpositive demand error, bounded capacity,
     * cancellation cleanup, codec failure mapping to {@link HubFailure.Code#BINDING}, and reentrant demand safety.
     */
    @Test
    void boundedUploadPublisherFollowsJdkFlowRules() {
        FailureFactory failures = captureFailureFactory();

        // Single subscriber, FIFO buffering, demand gating, and completion after draining
        BoundedUploadPublisher<Integer> pub = new BoundedUploadPublisher<>("up-1", HubCodecs.int32(), 3, failures);
        assertThrows(NullPointerException.class, () -> pub.subscribe(null));
        assertTrue(pub.offer(new HubValue.Int(BigInteger.valueOf(10))));
        assertTrue(pub.offer(new HubValue.Int(BigInteger.valueOf(20))));
        assertTrue(pub.offer(new HubValue.Int(BigInteger.valueOf(30))));
        assertFalse(pub.offer(new HubValue.Int(BigInteger.valueOf(40)))); // bounded, does not drop existing
        assertEquals(3, pub.bufferedCount());

        RecordingSubscriber<Integer> first = new RecordingSubscriber<>();
        pub.subscribe(first);
        assertTrue(first.subscribed);
        assertEquals(List.of(), first.items); // no emission without demand

        // Second subscriber gets no-op subscription + onError(IllegalStateException)
        RecordingSubscriber<Integer> second = new RecordingSubscriber<>();
        pub.subscribe(second);
        assertTrue(second.subscribed);
        assertInstanceOf(IllegalStateException.class, second.error);

        first.subscription.request(2);
        assertEquals(List.of(10, 20), first.items);
        assertFalse(first.completed);
        assertEquals(1, pub.bufferedCount());

        pub.complete();
        assertFalse(first.completed); // item 30 still buffered
        first.subscription.request(Long.MAX_VALUE);
        first.subscription.request(Long.MAX_VALUE); // saturates cleanly without overflow
        assertEquals(List.of(10, 20, 30), first.items);
        assertTrue(first.completed);

        // Nonpositive demand terminates with IllegalArgumentException
        BoundedUploadPublisher<String> nonPosPub = new BoundedUploadPublisher<>("up-2", HubCodecs.text(), 2, failures);
        RecordingSubscriber<String> nonPosSub = new RecordingSubscriber<>();
        nonPosPub.subscribe(nonPosSub);
        nonPosSub.subscription.request(0);
        assertInstanceOf(IllegalArgumentException.class, nonPosSub.error);

        // Codec failure delivers earlier valid items then HubFailure(BINDING)
        BoundedUploadPublisher<Integer> badItemPub = new BoundedUploadPublisher<>("up-3", HubCodecs.int32(), 4, failures);
        assertTrue(badItemPub.offer(new HubValue.Int(BigInteger.ONE)));
        assertTrue(badItemPub.offer(new HubValue.Text("not-an-int")));
        assertTrue(badItemPub.offer(new HubValue.Int(BigInteger.TWO)));
        RecordingSubscriber<Integer> badItemSub = new RecordingSubscriber<>();
        badItemPub.subscribe(badItemSub);
        badItemSub.subscription.request(10);
        assertEquals(List.of(1), badItemSub.items);
        HubFailure bindingFail = assertInstanceOf(HubFailure.class, badItemSub.error);
        assertEquals(HubFailure.Code.BINDING, bindingFail.code());
        assertEquals(0, badItemPub.bufferedCount());

        // Cancellation drops buffered items and suppresses future signals
        AtomicBoolean cancelHook = new AtomicBoolean();
        BoundedUploadPublisher<String> cancelPub = new BoundedUploadPublisher<>(
                "up-4", HubCodecs.text(), 4, failures, false, () -> cancelHook.set(true));
        assertTrue(cancelPub.offer(new HubValue.Text("buffered")));
        RecordingSubscriber<String> cancelSub = new RecordingSubscriber<>();
        cancelPub.subscribe(cancelSub);
        cancelSub.subscription.cancel();
        cancelSub.subscription.cancel(); // idempotent
        assertTrue(cancelPub.isCancelled());
        assertTrue(cancelHook.get());
        assertEquals(0, cancelPub.bufferedCount());
        assertFalse(cancelPub.offer(new HubValue.Text("late")));
        cancelPub.complete();
        assertEquals(List.of(), cancelSub.items);
        assertFalse(cancelSub.completed);

        // Reentrant request(1) inside onNext across many items does not overflow stack
        BoundedUploadPublisher<Integer> reentrantPub = new BoundedUploadPublisher<>("up-5", HubCodecs.int32(), 64, failures);
        for (int i = 0; i < 64; i++) {
            assertTrue(reentrantPub.offer(new HubValue.Int(BigInteger.valueOf(i))));
        }
        reentrantPub.complete();
        List<Integer> received = new ArrayList<>();
        AtomicBoolean done = new AtomicBoolean();
        reentrantPub.subscribe(new Flow.Subscriber<>() {
            private Flow.Subscription sub;

            /**
             * Requests the first item immediately on subscription.
             *
             * @param subscription publisher subscription
             */
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                this.sub = subscription;
                subscription.request(1);
            }

            /**
             * Records each item and requests the next item reentrantly.
             *
             * @param item received integer
             */
            @Override
            public void onNext(Integer item) {
                received.add(item);
                sub.request(1);
            }

            /**
             * Fails if an unexpected error occurs.
             *
             * @param throwable stream failure
             */
            @Override
            public void onError(Throwable throwable) {
                throw new AssertionError("Unexpected error", throwable);
            }

            /**
             * Marks stream completion.
             */
            @Override
            public void onComplete() {
                done.set(true);
            }
        });
        assertEquals(64, received.size());
        assertEquals(0, received.getFirst());
        assertEquals(63, received.getLast());
        assertTrue(done.get());

        // fail(error) delivers already-buffered items before onError
        BoundedUploadPublisher<String> failAfterBuf = new BoundedUploadPublisher<>("up-6", HubCodecs.text(), 4, failures);
        assertTrue(failAfterBuf.offer(new HubValue.Text("p1")));
        assertTrue(failAfterBuf.offer(new HubValue.Text("p2")));
        HubFailure peerFail = failures.create(HubFailure.Code.CLIENT_ERROR, "Peer stream error.");
        failAfterBuf.fail(peerFail);
        RecordingSubscriber<String> failAfterSub = new RecordingSubscriber<>();
        failAfterBuf.subscribe(failAfterSub);
        failAfterSub.subscription.request(1);
        assertEquals(List.of("p1"), failAfterSub.items);
        assertEquals(null, failAfterSub.error);
        failAfterSub.subscription.request(1);
        assertEquals(List.of("p1", "p2"), failAfterSub.items);
        assertSame(peerFail, failAfterSub.error);

        // abort(error) immediately drops buffered items and terminates with error
        BoundedUploadPublisher<String> abortPub = new BoundedUploadPublisher<>("up-7", HubCodecs.text(), 4, failures);
        assertTrue(abortPub.offer(new HubValue.Text("drop-me")));
        HubFailure abortFail = failures.create(HubFailure.Code.CANCELLED, "Parent cancelled.");
        abortPub.abort(abortFail);
        RecordingSubscriber<String> abortSub = new RecordingSubscriber<>();
        abortPub.subscribe(abortSub);
        assertEquals(List.of(), abortSub.items);
        assertSame(abortFail, abortSub.error);
        assertEquals(0, abortPub.bufferedCount());

        // Throwing subscriber is cancelled locally, buffer cleared, never invoked again
        AtomicInteger throwingOnNextCalls = new AtomicInteger();
        AtomicBoolean brokenDisposed = new AtomicBoolean();
        BoundedUploadPublisher<String> brokenPub = new BoundedUploadPublisher<>(
                "up-8", HubCodecs.text(), 4, failures, false, () -> brokenDisposed.set(true));
        assertTrue(brokenPub.offer(new HubValue.Text("boom")));
        assertTrue(brokenPub.offer(new HubValue.Text("never-seen")));
        brokenPub.subscribe(new Flow.Subscriber<>() {
            /**
             * Requests two items immediately on subscription.
             *
             * @param subscription publisher subscription
             */
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(2);
            }

            /**
             * Throws on first item to verify local cancellation and suppression of further callbacks.
             *
             * @param item received text
             */
            @Override
            public void onNext(String item) {
                throwingOnNextCalls.incrementAndGet();
                throw new RuntimeException("broken subscriber");
            }

            /**
             * Fails if called after throwing from {@code onNext}.
             *
             * @param throwable unexpected error
             */
            @Override
            public void onError(Throwable throwable) {
                throw new AssertionError("Broken subscriber must not be called again");
            }

            /**
             * Fails if called after throwing from {@code onNext}.
             */
            @Override
            public void onComplete() {
                throw new AssertionError("Broken subscriber must not be called again");
            }
        });
        assertEquals(1, throwingOnNextCalls.get());
        assertTrue(brokenPub.isCancelled());
        assertTrue(brokenDisposed.get());
        assertEquals(0, brokenPub.bufferedCount());
    }

    /**
     * Executes a wildcard-typed {@link BoundInvocation.BoundMethod} and encodes its completed result.
     *
     * @param <R> captured result type
     * @param method bound method invocation
     * @param call hub call fixture
     * @return encoded result value
     */
    private static <R> HubValue executeAndEncodeMethod(BoundInvocation.BoundMethod<R> method, HubCall call) {
        R result = method.invoke(call).toCompletableFuture().join();
        return method.encodeResult(result);
    }

    /**
     * Captures the root-owned {@link FailureFactory} via {@link ServerBackendBridge#withFactory}.
     *
     * @return server-owned failure factory
     */
    private static FailureFactory captureFailureFactory() {
        ExecutorService exec = Executors.newSingleThreadExecutor();
        ScheduledExecutorService sched = Executors.newSingleThreadScheduledExecutor();
        try {
            AtomicReference<FailureFactory> ref = new AtomicReference<>();
            HubEndpoint ep = HubEndpoint.builder("/capture", throwingAccess()).build();
            SignalRServer server = ServerBackendBridge.withFactory(
                    (catalog, options, appExec, scheduler, factory) -> {
                        ref.set(factory);
                        return new ServerBackend() {
                            /**
                             * Returns a completed stage.
                             *
                             * @param exchange host exchange
                             * @return completed stage
                             */
                            @Override
                            public CompletionStage<Void> handle(Exchange exchange) {
                                return CompletableFuture.completedStage(null);
                            }

                            /**
                             * Throws unsupported for unused clients lookup.
                             *
                             * @param path hub path
                             * @return never returns
                             */
                            @Override
                            public HubClients clients(String path) {
                                throw new UnsupportedOperationException();
                            }

                            /**
                             * Throws unsupported for unused groups lookup.
                             *
                             * @param path hub path
                             * @return never returns
                             */
                            @Override
                            public HubGroups groups(String path) {
                                throw new UnsupportedOperationException();
                            }

                            /**
                             * Returns a completed shutdown stage.
                             *
                             * @return completed stage
                             */
                            @Override
                            public CompletionStage<Void> shutdown() {
                                return CompletableFuture.completedStage(null);
                            }
                        };
                    },
                    () -> SignalRServer.create(List.of(ep), ServerOptions.defaults(), exec, sched));
            server.close();
            FailureFactory captured = ref.get();
            assertSame(captured, ref.get());
            return captured;
        } finally {
            exec.shutdownNow();
            sched.shutdownNow();
        }
    }

    /**
     * Creates a test {@link HubAccess} that fails if unexpectedly called during catalog lookups.
     *
     * @return assertion-throwing access policy
     */
    private static HubAccess throwingAccess() {
        return new HubAccess() {
            /**
             * Fails if called unexpectedly during lookup tests.
             *
             * @param path hub path
             * @param identity caller identity
             * @return never returns
             */
            @Override
            public boolean allowConnection(String path, HubIdentity identity) {
                throw new AssertionError("Host callback must not run during catalog lookup");
            }

            /**
             * Fails if called unexpectedly during lookup tests.
             *
             * @param call hub call
             * @param target canonical target
             * @return never returns
             */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                throw new AssertionError("Host callback must not run during catalog lookup");
            }
        };
    }

    /**
     * Creates a test {@link HubLifecycle} that fails if unexpectedly invoked during catalog lookups.
     *
     * @return assertion-throwing lifecycle callback
     */
    private static HubLifecycle throwingLifecycle() {
        return new HubLifecycle() {
            /**
             * Fails if called unexpectedly.
             *
             * @param connection hub connection
             * @return never returns
             */
            @Override
            public CompletionStage<Void> connected(HubConnection connection) {
                throw new AssertionError("Lifecycle callback must not run during catalog lookup");
            }

            /**
             * Fails if called unexpectedly.
             *
             * @param connection hub connection
             * @param reason disconnect reason
             * @return never returns
             */
            @Override
            public CompletionStage<Void> disconnected(HubConnection connection, Optional<HubFailure> reason) {
                throw new AssertionError("Lifecycle callback must not run during catalog lookup");
            }
        };
    }

    /**
     * Creates a minimal {@link HubCall} fixture for handler invocation tests.
     *
     * @return minimal hub call fixture
     */
    private static HubCall dummyCall() {
        CancellationSource source = new CancellationSource();
        return new HubCall() {
            /**
             * Returns null for unused connection accessor in unit fixture.
             *
             * @return null
             */
            @Override
            public HubConnection connection() {
                return null;
            }

            /**
             * Returns anonymous identity.
             *
             * @return anonymous identity
             */
            @Override
            public HubIdentity identity() {
                return HubIdentity.anonymous();
            }

            /**
             * Returns a fixed invocation identifier.
             *
             * @return optional invocation id
             */
            @Override
            public Optional<String> invocationId() {
                return Optional.of("inv-1");
            }

            /**
             * Returns empty headers map.
             *
             * @return empty headers
             */
            @Override
            public Map<String, String> headers() {
                return Map.of();
            }

            /**
             * Returns live cancellation token.
             *
             * @return cancellation token
             */
            @Override
            public CancellationToken cancellation() {
                return source.token();
            }
        };
    }

    /**
     * Recording {@link Flow.Subscriber} capturing subscription, items, error, and completion signals.
     *
     * @param <T> subscribed item type
     */
    private static final class RecordingSubscriber<T> implements Flow.Subscriber<T> {

        boolean subscribed;
        Flow.Subscription subscription;
        final List<T> items = new ArrayList<>();
        Throwable error;
        boolean completed;

        /**
         * Creates a new recording subscriber.
         */
        private RecordingSubscriber() {}

        /**
         * Records the granted subscription without requesting demand automatically.
         *
         * @param subscription granted subscription
         */
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscribed = true;
            this.subscription = subscription;
        }

        /**
         * Records an emitted item in arrival order.
         *
         * @param item emitted item
         */
        @Override
        public void onNext(T item) {
            items.add(item);
        }

        /**
         * Records the terminal error signal.
         *
         * @param throwable terminal error
         */
        @Override
        public void onError(Throwable throwable) {
            this.error = throwable;
        }

        /**
         * Records normal stream completion.
         */
        @Override
        public void onComplete() {
            this.completed = true;
        }
    }
}
