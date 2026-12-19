package host.signalr.boot;

import io.github.izuloom.korda.signalr.CancellationToken;
import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubAudience;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubConnection;
import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.HubException;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.HubLifecycle;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.SignalRServer;
import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Constructs all eight SR-I01 and Java-only {@link HubEndpoint} fixtures purely through public SR-API.
 * Duplicates zero SignalR framing, serialization, routing, or transport logic.
 */
public final class LabEndpoints {
    /** Reusable nullable UTF-8 text codec for Echo and CallEcho methods. */
    private static final HubCodec<Optional<String>> NULLABLE_TEXT = HubCodecs.nullable(HubCodecs.text());
    /** Explicit DTO codec preserving exact PascalCase {@code Name} and {@code Value} properties. */
    private static final HubCodec<TsCustomObject> CUSTOM_OBJECT_CODEC = new TsCustomObjectCodec();
    /** Non-blocking 5 ms delay executor matching ReferenceHost {@code DefaultHub.Stream} cadence. */
    private static final Executor FIVE_MS_DELAY = CompletableFuture.delayedExecutor(5, TimeUnit.MILLISECONDS);

    /** Prevents instantiation of this factory class. */
    private LabEndpoints() {}

    /**
     * Explicit DTO matching the TypeScript {@code TestHub} {@code CustomObject} fixture.
     *
     * @param name optional {@code Name} property
     * @param value integer {@code Value} property
     */
    public record TsCustomObject(Optional<String> name, int value) {}

    /**
     * Explicit {@link HubCodec} for {@link TsCustomObject} preserving exact PascalCase {@code Name} and {@code Value}
     * keys in both JSON and MessagePack encodings.
     */
    private static final class TsCustomObjectCodec implements HubCodec<TsCustomObject> {
        /** Creates the strict PascalCase custom object codec. */
        private TsCustomObjectCodec() {}

        /**
         * Decodes a {@link HubValue.ObjectValue} containing {@code Value} and optional {@code Name}.
         *
         * @param value wire hub value
         * @return decoded custom object
         */
        @Override
        public TsCustomObject decode(HubValue value) {
            if (!(value instanceof HubValue.ObjectValue obj)) {
                throw new IllegalArgumentException("Expected object for TsCustomObject");
            }
            Map<String, HubValue> fields = obj.fields();
            for (String key : fields.keySet()) {
                if (!"Name".equals(key) && !"Value".equals(key)) {
                    throw new IllegalArgumentException("Unexpected TsCustomObject field: " + key);
                }
            }
            HubValue rawVal = fields.get("Value");
            if (rawVal == null) {
                throw new IllegalArgumentException("Missing required TsCustomObject field 'Value'");
            }
            int intVal = HubCodecs.int32().decode(rawVal);
            HubValue rawName = fields.get("Name");
            Optional<String> name = rawName == null ? Optional.empty() : NULLABLE_TEXT.decode(rawName);
            return new TsCustomObject(name, intVal);
        }

        /**
         * Encodes a {@link TsCustomObject} with exact PascalCase keys {@code Name} and {@code Value}.
         *
         * @param value custom object value
         * @return wire object value
         */
        @Override
        public HubValue encode(TsCustomObject value) {
            Objects.requireNonNull(value, "value");
            Map<String, HubValue> fields = new LinkedHashMap<>();
            fields.put("Name", NULLABLE_TEXT.encode(value.name()));
            fields.put("Value", new HubValue.Int(BigInteger.valueOf(value.value())));
            return new HubValue.ObjectValue(fields);
        }
    }

    /**
     * Builds the {@code /default} hub endpoint with stateful reconnect enabled.
     *
     * @param state shared observation state
     * @return configured {@code /default} endpoint
     */
    public static HubEndpoint defaultHub(LabState state) {
        HubCodec<String> text = HubCodecs.text();
        HubCodec<Integer> int32 = HubCodecs.int32();
        return HubEndpoint.builder("/default", authenticatedAccess())
            .statefulReconnect(true)
            .lifecycle(observingLifecycle("/default", state))
            .method("HelloWorld", a -> Boolean.TRUE, text, (call, ignored) -> {
                recordCall(state, "/default", call, "HelloWorld");
                return CompletableFuture.completedFuture("Hello World!");
            })
            .method("Echo", a -> a.next(NULLABLE_TEXT), NULLABLE_TEXT, (call, msg) -> {
                recordCall(state, "/default", call, "Echo");
                return CompletableFuture.completedFuture(msg);
            })
            .method("GetCallerConnectionId", a -> Boolean.TRUE, text, (call, ignored) ->
                CompletableFuture.completedFuture(call.connection().connectionId()))
            .action("CallEcho", a -> a.next(NULLABLE_TEXT), (call, msg) -> {
                recordCall(state, "/default", call, "CallEcho");
                HubValue arg = msg.<HubValue>map(HubValue.Text::new).orElse(HubValue.Null.INSTANCE);
                return call.connection().clients().send(singletonConnection(call), "Echo", List.of(arg));
            })
            .action("CallHandlerThatDoesntExist", a -> Boolean.TRUE, (call, ignored) -> {
                recordCall(state, "/default", call, "CallHandlerThatDoesntExist");
                return call.connection().clients().send(singletonConnection(call), "NoClientHandler", List.of());
            })
            .method("InvokeException", a -> Boolean.TRUE, text, (call, ignored) -> {
                recordCall(state, "/default", call, "InvokeException");
                throw new IllegalStateException("internal-unexposed-failure");
            })
            .method("SafeFailure", a -> Boolean.TRUE, text, (call, ignored) -> {
                recordCall(state, "/default", call, "SafeFailure");
                throw new HubException("test-denied");
            })
            .action("Abort", a -> Boolean.TRUE, (call, ignored) -> {
                recordCall(state, "/default", call, "Abort");
                call.connection().abort();
                return CompletableFuture.completedFuture(null);
            })
            .stream("Stream", a -> a.next(int32), int32, (call, count) -> {
                state.recordEvent("stream_start", "/default", call.connection().connectionId(),
                    userLabel(call.identity()), "Stream:" + count);
                return new RangeStreamPublisher(count, call, state);
            })
            .stream("StreamException", a -> Boolean.TRUE, int32, (call, ignored) -> {
                state.recordEvent("stream_start", "/default", call.connection().connectionId(),
                    userLabel(call.identity()), "StreamException");
                throw new IllegalStateException("internal-stream-exception");
            })
            .stream("StreamBroken", a -> Boolean.TRUE, text, (call, ignored) -> {
                state.recordEvent("stream_start", "/default", call.connection().connectionId(),
                    userLabel(call.identity()), "StreamBroken");
                return new BrokenStreamPublisher();
            })
            .stream("StreamEcho", a -> a.upload(text), text, (call, upload) -> {
                state.recordEvent("stream_start", "/default", call.connection().connectionId(),
                    userLabel(call.identity()), "StreamEcho");
                return new PassThroughStreamPublisher<>(upload, state, "/default", "StreamEcho", call);
            })
            .stream("StreamEchoInt", a -> a.upload(int32), int32, (call, upload) -> {
                state.recordEvent("stream_start", "/default", call.connection().connectionId(),
                    userLabel(call.identity()), "StreamEchoInt");
                return new PassThroughStreamPublisher<>(upload, state, "/default", "StreamEchoInt", call);
            })
            .stream("StreamIAsyncConsumer", a -> a.upload(int32), int32, (call, upload) -> {
                state.recordEvent("stream_start", "/default", call.connection().connectionId(),
                    userLabel(call.identity()), "StreamIAsyncConsumer");
                return new PassThroughStreamPublisher<>(upload, state, "/default", "StreamIAsyncConsumer", call);
            })
            .build();
    }

    /**
     * Builds the {@code /default-nowebsockets} hub endpoint with stateful reconnect disabled.
     *
     * @param state shared observation state
     * @return configured {@code /default-nowebsockets} endpoint
     */
    public static HubEndpoint defaultNoWebSocketsHub(LabState state) {
        return HubEndpoint.builder("/default-nowebsockets", authenticatedAccess())
            .statefulReconnect(false)
            .lifecycle(observingLifecycle("/default-nowebsockets", state))
            .method("Echo", a -> a.next(NULLABLE_TEXT), NULLABLE_TEXT, (call, msg) -> {
                recordCall(state, "/default-nowebsockets", call, "Echo");
                return CompletableFuture.completedFuture(msg);
            })
            .method("GetCallerConnectionId", a -> Boolean.TRUE, HubCodecs.text(), (call, ignored) ->
                CompletableFuture.completedFuture(call.connection().connectionId()))
            .build();
    }

    /**
     * Builds the {@code /authRefreshHub} hub endpoint with authentication refresh, expiry close, and replay enabled.
     *
     * @param state shared observation and policy state
     * @return configured {@code /authRefreshHub} endpoint
     */
    public static HubEndpoint authRefreshHub(LabState state) {
        HubCodec<String> text = HubCodecs.text();
        HubAccess access = new HubAccess() {
            /**
             * Admits authenticated identities to {@code /authRefreshHub}.
             *
             * @param path hub path
             * @param identity caller identity
             * @return true if authenticated
             */
            @Override
            public boolean allowConnection(String path, HubIdentity identity) {
                return identity.authenticated();
            }

            /**
             * Requires {@code protected} scope for {@code ScopeProtected} and authentication for all other targets.
             *
             * @param call current invocation context
             * @param target canonical target name
             * @return true if authorized
             */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                if (!call.identity().authenticated()) {
                    return false;
                }
                if ("ScopeProtected".equals(target)) {
                    return call.identity().claims().getOrDefault("scope", List.of()).contains("protected");
                }
                return true;
            }

            /**
             * Evaluates refresh policy mirroring {@code ReferenceHost/HostRunner.cs} while honoring private barriers.
             *
             * @param path hub path
             * @param previous current identity
             * @param proposed replacement identity
             * @return true to accept refresh, false to reject
             */
            @Override
            public boolean allowRefresh(String path, HubIdentity previous, HubIdentity proposed) {
                int delayMs = state.policy().refreshBarrierDelayMs();
                if (delayMs > 0) {
                    try {
                        Thread.sleep(Math.min(delayMs, 5_000));
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
                try {
                    state.waitIfArmedAsync("auth:refresh", null).get(15, TimeUnit.SECONDS);
                } catch (Exception ex) {
                    return false;
                }
                if (!previous.authenticated() || !proposed.authenticated()
                        || !previous.issuer().equals(proposed.issuer())
                        || !previous.tenant().equals(proposed.tenant())
                        || !previous.subject().equals(proposed.subject())
                        || !previous.userId().equals(proposed.userId())) {
                    state.recordAuthRefresh(null, previous.subject(), proposed.subject(), false);
                    return false;
                }
                if (state.policy().vetoRefresh()) {
                    state.recordAuthRefresh(null, previous.subject(), proposed.subject(), false);
                    return false;
                }
                if (!state.policy().allowScopeChange()) {
                    List<String> oldScopes = new ArrayList<>(previous.claims().getOrDefault("scope", List.of()));
                    List<String> newScopes = new ArrayList<>(proposed.claims().getOrDefault("scope", List.of()));
                    Collections.sort(oldScopes);
                    Collections.sort(newScopes);
                    if (!oldScopes.equals(newScopes)) {
                        state.recordAuthRefresh(null, previous.subject(), proposed.subject(), false);
                        return false;
                    }
                }
                state.recordAuthRefresh(null, previous.subject(), proposed.subject(), true);
                return true;
            }
        };

        return HubEndpoint.builder("/authRefreshHub", access)
            .statefulReconnect(true)
            .authenticationRefresh(true)
            .closeOnAuthenticationExpiration(true)
            .lifecycle(observingLifecycle("/authRefreshHub", state))
            .method("Echo", a -> a.next(NULLABLE_TEXT), NULLABLE_TEXT, (call, msg) -> {
                recordCall(state, "/authRefreshHub", call, "Echo");
                return CompletableFuture.completedFuture(msg);
            })
            .method("ScopeProtected", a -> Boolean.TRUE, text, (call, ignored) -> {
                recordCall(state, "/authRefreshHub", call, "ScopeProtected");
                return CompletableFuture.completedFuture("ok");
            })
            .action("SendToUser", a -> new String[] { a.next(text), a.next(text) }, (call, pair) -> {
                String userId = pair[0];
                String message = pair[1];
                if (!LabTokenService.isSubject(userId)) {
                    throw new HubException("test-denied");
                }
                recordCall(state, "/authRefreshHub", call, "SendToUser:" + userId);
                String tenantKey = LabTokenService.ownerKey(call.identity().tenant(), userId);
                HubAudience targetUser = new HubAudience(HubAudience.Kind.USERS, Set.of(tenantKey), Set.of());
                return fanOutSend(call, targetUser, "Receive", List.of(new HubValue.Text(message)));
            })
            .build();
    }

    /**
     * Builds the {@code /testhub} TypeScript interoperability fixture with stateful reconnect enabled.
     *
     * @param state shared observation state
     * @return configured {@code /testhub} endpoint
     */
    public static HubEndpoint testHub(LabState state) {
        HubCodec<String> text = HubCodecs.text();
        HubCodec<Integer> int32 = HubCodecs.int32();
        return HubEndpoint.builder("/testhub", authenticatedAccess())
            .statefulReconnect(true)
            .lifecycle(observingLifecycle("/testhub", state))
            .method("Echo", a -> a.next(NULLABLE_TEXT), NULLABLE_TEXT, (call, msg) -> {
                recordCall(state, "/testhub", call, "Echo");
                return CompletableFuture.completedFuture(msg);
            })
            .method("GetCallerConnectionId", a -> Boolean.TRUE, text, (call, ignored) ->
                CompletableFuture.completedFuture(call.connection().connectionId()))
            .action("InvokeWithString", a -> a.next(text), (call, msg) -> {
                recordCall(state, "/testhub", call, "InvokeWithString");
                return call.connection().clients().send(singletonConnection(call), "Message",
                    List.of(new HubValue.Text(msg)));
            })
            .action("SendCustomObject", a -> a.next(CUSTOM_OBJECT_CODEC), (call, obj) -> {
                recordCall(state, "/testhub", call, "SendCustomObject");
                return call.connection().clients().send(singletonConnection(call), "CustomObject",
                    List.of(CUSTOM_OBJECT_CODEC.encode(obj)));
            })
            .action("ThrowException", a -> a.next(text), (call, msg) -> {
                recordCall(state, "/testhub", call, "ThrowException");
                throw new IllegalStateException(msg);
            })
            .stream("StreamThrowException", a -> a.next(text), text, (call, msg) -> {
                state.recordEvent("stream_start", "/testhub", call.connection().connectionId(),
                    userLabel(call.identity()), "StreamThrowException");
                throw new IllegalStateException(msg);
            })
            .stream("Stream", a -> Boolean.TRUE, text, (call, ignored) -> {
                state.recordEvent("stream_start", "/testhub", call.connection().connectionId(),
                    userLabel(call.identity()), "Stream");
                return new SequenceStreamPublisher<>(List.of("a", "b", "c"), call.cancellation());
            })
            .stream("EmptyStream", a -> Boolean.TRUE, int32, (call, ignored) -> {
                state.recordEvent("stream_start", "/testhub", call.connection().connectionId(),
                    userLabel(call.identity()), "EmptyStream");
                return new SequenceStreamPublisher<>(List.of(), call.cancellation());
            })
            .stream("InfiniteStream", a -> Boolean.TRUE, text, (call, ignored) -> {
                state.recordEvent("stream_start", "/testhub", call.connection().connectionId(),
                    userLabel(call.identity()), "InfiniteStream");
                return new InfiniteStreamPublisher(call, state);
            })
            .method("StreamingConcat", a -> a.upload(text), text, (call, upload) -> {
                state.recordEvent("stream_start", "/testhub", call.connection().connectionId(),
                    userLabel(call.identity()), "StreamingConcat");
                return collectConcat(upload, call, state);
            })
            .build();
    }

    /**
     * Builds the {@code /lab} hub endpoint combining {@code Counted}, {@code Gate}, {@code AskClient},
     * and tenant-scoped group operations on one stateful-reconnect-enabled endpoint.
     *
     * @param state shared observation and barrier state
     * @return configured {@code /lab} endpoint
     */
    public static HubEndpoint labHub(LabState state) {
        HubCodec<String> text = HubCodecs.text();
        HubCodec<Integer> int32 = HubCodecs.int32();
        return HubEndpoint.builder("/lab", authenticatedAccess())
            .statefulReconnect(true)
            .lifecycle(observingLifecycle("/lab", state))
            .method("Echo", a -> a.next(NULLABLE_TEXT), NULLABLE_TEXT, (call, msg) -> {
                recordCall(state, "/lab", call, "Echo");
                return CompletableFuture.completedFuture(msg);
            })
            .method("GetCallerConnectionId", a -> Boolean.TRUE, text, (call, ignored) ->
                CompletableFuture.completedFuture(call.connection().connectionId()))
            .action("Abort", a -> Boolean.TRUE, (call, ignored) -> {
                recordCall(state, "/lab", call, "Abort");
                call.connection().abort();
                return CompletableFuture.completedFuture(null);
            })
            .method("Counted", a -> a.next(text), int32, (call, key) -> {
                int count = state.incrementCounted(key);
                state.recordEvent("counted_entry", "/lab", call.connection().connectionId(),
                    userLabel(call.identity()), key + "=" + count);
                return state.waitIfArmedAsync("counted:" + key, call.connection().aborted())
                    .thenApply(ignored -> count);
            })
            .stream("Gate", a -> a.next(int32), int32, (call, count) -> {
                state.recordEvent("gate_start", "/lab", call.connection().connectionId(),
                    userLabel(call.identity()), "Gate:" + count);
                return new GateStreamPublisher(count, call, state);
            })
            .method("AskClient", a -> a.next(int32), int32, (call, n) -> {
                String connId = call.connection().connectionId();
                state.recordEvent("ask_client_start", "/lab", connId, userLabel(call.identity()), "AskClient:" + n);
                return call.connection().clients().invoke(
                    connId,
                    "Calculate",
                    List.of(new HubValue.Int(BigInteger.valueOf(n))),
                    int32,
                    Duration.ofSeconds(5),
                    call.cancellation()
                ).thenApply(result -> {
                    state.recordEvent("ask_client_complete", "/lab", connId,
                        userLabel(call.identity()), "AskClient:" + n + "->" + result);
                    return result;
                });
            })
            .action("Join", a -> a.next(text), (call, group) -> {
                String tenantGroup = LabTokenService.ownerKey(call.identity().tenant(), group);
                return call.connection().groups().add(call.connection().connectionId(), tenantGroup)
                    .thenRun(() -> state.recordEvent("group_join", "/lab",
                        call.connection().connectionId(), userLabel(call.identity()), group));
            })
            .action("Leave", a -> a.next(text), (call, group) -> {
                String tenantGroup = LabTokenService.ownerKey(call.identity().tenant(), group);
                return call.connection().groups().remove(call.connection().connectionId(), tenantGroup)
                    .thenRun(() -> state.recordEvent("group_leave", "/lab",
                        call.connection().connectionId(), userLabel(call.identity()), group));
            })
            .action("Publish", a -> new String[] { a.next(text), a.next(text) }, (call, pair) -> {
                String group = pair[0];
                String value = pair[1];
                String tenantGroup = LabTokenService.ownerKey(call.identity().tenant(), group);
                state.recordEvent("group_publish", "/lab", call.connection().connectionId(),
                    userLabel(call.identity()), group + ":" + value);
                HubAudience target = new HubAudience(HubAudience.Kind.GROUPS, Set.of(tenantGroup), Set.of());
                return fanOutSend(call, target, "GroupValue", List.of(new HubValue.Text(value)));
            })
            .build();
    }

    /**
     * Builds the {@code /lab2} hub endpoint isolating group membership from {@code /lab}.
     *
     * @param state shared observation state
     * @return configured {@code /lab2} endpoint
     */
    public static HubEndpoint lab2Hub(LabState state) {
        HubCodec<String> text = HubCodecs.text();
        return HubEndpoint.builder("/lab2", authenticatedAccess())
            .statefulReconnect(false)
            .lifecycle(observingLifecycle("/lab2", state))
            .method("Echo", a -> a.next(NULLABLE_TEXT), NULLABLE_TEXT, (call, msg) -> {
                recordCall(state, "/lab2", call, "Echo");
                return CompletableFuture.completedFuture(msg);
            })
            .action("Join", a -> a.next(text), (call, group) -> {
                String tenantGroup = LabTokenService.ownerKey(call.identity().tenant(), group);
                return call.connection().groups().add(call.connection().connectionId(), tenantGroup)
                    .thenRun(() -> state.recordEvent("group_join", "/lab2",
                        call.connection().connectionId(), userLabel(call.identity()), group));
            })
            .action("Leave", a -> a.next(text), (call, group) -> {
                String tenantGroup = LabTokenService.ownerKey(call.identity().tenant(), group);
                return call.connection().groups().remove(call.connection().connectionId(), tenantGroup)
                    .thenRun(() -> state.recordEvent("group_leave", "/lab2",
                        call.connection().connectionId(), userLabel(call.identity()), group));
            })
            .action("Publish", a -> new String[] { a.next(text), a.next(text) }, (call, pair) -> {
                String group = pair[0];
                String value = pair[1];
                String tenantGroup = LabTokenService.ownerKey(call.identity().tenant(), group);
                state.recordEvent("group_publish", "/lab2", call.connection().connectionId(),
                    userLabel(call.identity()), group + ":" + value);
                HubAudience target = new HubAudience(HubAudience.Kind.GROUPS, Set.of(tenantGroup), Set.of());
                return fanOutSend(call, target, "GroupValue", List.of(new HubValue.Text(value)));
            })
            .build();
    }

    /**
     * Builds the Java-only {@code /chat} fixture matching the exact SR-API example, optionally extended with
     * {@code RequestName} when {@code extended} is true.
     *
     * @param state shared observation state
     * @param extended when true, appends {@code RequestName} delegating to {@link #requestName(HubCall)}
     * @return configured {@code /chat} endpoint
     */
    public static HubEndpoint chatHub(LabState state, boolean extended) {
        HubAccess policy = new HubAccess() {
            /**
             * Permits authenticated principals to connect to {@code /chat}.
             *
             * @param path hub path
             * @param id caller identity
             * @return true if authenticated
             */
            @Override
            public boolean allowConnection(String path, HubIdentity id) {
                return id.authenticated();
            }

            /**
             * Requires the {@code chat} scope claim on every invocation.
             *
             * @param call current invocation context
             * @param target canonical target name
             * @return true if caller holds scope {@code chat}
             */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                return call.identity().claims().getOrDefault("scope", List.of()).contains("chat");
            }
        };
        HubCodec<String> text = HubCodecs.text();
        HubEndpoint.Builder builder = HubEndpoint.builder("/chat", policy)
            .lifecycle(observingLifecycle("/chat", state))
            .method("Echo", a -> a.next(text), text, (call, s) -> CompletableFuture.completedFuture(s))
            .stream("Mirror", a -> a.upload(text), text, (call, input) -> input);
        if (extended) {
            builder.method("RequestName", a -> Boolean.TRUE, text, (call, ignored) -> requestName(call));
        }
        return builder.build();
    }

    /**
     * Exact SR-API reverse-invocation example requesting {@code Name} from the calling connection.
     *
     * @param call active hub call
     * @return completion stage yielding the client's returned name
     */
    public static CompletionStage<String> requestName(HubCall call) {
        HubConnection c = call.connection();
        return c.clients().invoke(
            c.connectionId(),
            "Name",
            List.of(),
            HubCodecs.text(),
            Duration.ofSeconds(5),
            call.cancellation());
    }

    /**
     * Exact SR-API group-announcement example adding {@code connectionId} to {@code room} and sending
     * {@code Notice("ready")} on {@code /chat}.
     *
     * @param server active SignalR server
     * @param connectionId caller connection ID to add to {@code room}
     * @return completion stage tracking add and broadcast completion
     */
    public static CompletionStage<Void> announce(SignalRServer server, String connectionId) {
        HubAudience room = new HubAudience(HubAudience.Kind.GROUPS, Set.of("room"), Set.of());
        return server.groups("/chat").add(connectionId, "room").thenCompose(ignored ->
            server.clients("/chat").send(room, "Notice", List.of(new HubValue.Text("ready"))));
    }

    /**
     * Builds the Java-only {@code /anonymous} fixture allowing anonymous admission and {@code Echo} alone,
     * with refresh and stateful reconnect disabled.
     *
     * @param state shared observation state
     * @return configured {@code /anonymous} endpoint
     */
    public static HubEndpoint anonymousHub(LabState state) {
        HubAccess policy = new HubAccess() {
            /**
             * Admits verified anonymous (or authenticated) connections to {@code /anonymous}.
             *
             * @param path hub path
             * @param identity verified identity
             * @return true
             */
            @Override
            public boolean allowConnection(String path, HubIdentity identity) {
                return true;
            }

            /**
             * Permits only the {@code Echo} target on {@code /anonymous}.
             *
             * @param call current invocation context
             * @param target canonical target name
             * @return true solely for {@code Echo}
             */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                return "Echo".equals(target);
            }
        };
        return HubEndpoint.builder("/anonymous", policy)
            .statefulReconnect(false)
            .authenticationRefresh(false)
            .closeOnAuthenticationExpiration(false)
            .lifecycle(observingLifecycle("/anonymous", state))
            .method("Echo", a -> a.next(NULLABLE_TEXT), NULLABLE_TEXT, (call, msg) -> {
                recordCall(state, "/anonymous", call, "Echo");
                return CompletableFuture.completedFuture(msg);
            })
            .build();
    }

    /**
     * Creates a standard authenticated-only {@link HubAccess} policy.
     *
     * @return access policy requiring authenticated callers
     */
    private static HubAccess authenticatedAccess() {
        return new HubAccess() {
            /**
             * Permits authenticated connections.
             *
             * @param path hub path
             * @param identity caller identity
             * @return true if authenticated
             */
            @Override
            public boolean allowConnection(String path, HubIdentity identity) {
                return identity.authenticated();
            }

            /**
             * Permits invocations from authenticated callers.
             *
             * @param call current invocation
             * @param target canonical target
             * @return true if authenticated
             */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                return call.identity().authenticated();
            }
        };
    }

    /**
     * Creates a {@link HubLifecycle} recording active connection open and close observations.
     *
     * @param route canonical endpoint path
     * @param state observation store
     * @return lifecycle observer
     */
    private static HubLifecycle observingLifecycle(String route, LabState state) {
        return new HubLifecycle() {
            /**
             * Records connection activation.
             *
             * @param connection activated logical connection
             * @return completed stage
             */
            @Override
            public CompletionStage<Void> connected(HubConnection connection) {
                state.recordConnectionOpened(route, connection.connectionId(), userLabel(connection.identity()));
                return CompletableFuture.completedFuture(null);
            }

            /**
             * Records connection termination.
             *
             * @param connection closed logical connection
             * @param reason optional failure reason
             * @return completed stage
             */
            @Override
            public CompletionStage<Void> disconnected(HubConnection connection, Optional<HubFailure> reason) {
                state.recordConnectionClosed(route, connection.connectionId(),
                    userLabel(connection.identity()), reason.map(f -> f.code().name()).orElse(null));
                return CompletableFuture.completedFuture(null);
            }
        };
    }

    /**
     * Dispatches a multi-recipient {@code GROUPS} or {@code USERS} fan-out message, absorbing per-peer
     * {@link HubFailure.Code#DISCONNECTED} errors when the calling connection itself remains open so stale
     * half-open peers do not fail healthy callers' invocations while still propagating all other failures.
     *
     * @param call current invocation context
     * @param target multi-recipient audience
     * @param method client target method name
     * @param args encoded argument values
     * @return completion stage settling once fan-out completes
     */
    private static CompletionStage<Void> fanOutSend(
            HubCall call,
            HubAudience target,
            String method,
            List<HubValue> args) {
        return call.connection().clients().send(target, method, args).handle((ignored, error) -> {
            if (error == null) {
                return null;
            }
            Throwable unwrapped = error;
            while (unwrapped instanceof CompletionException && unwrapped.getCause() != null) {
                unwrapped = unwrapped.getCause();
            }
            if (unwrapped instanceof HubFailure failure
                    && failure.code() == HubFailure.Code.DISCONNECTED
                    && !call.connection().aborted().isCancelled()) {
                return null;
            }
            if (error instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new CompletionException(error);
        });
    }

    /**
     * Builds a singleton connection audience targeting the caller of {@code call}.
     *
     * @param call current invocation
     * @return caller connection audience
     */
    private static HubAudience singletonConnection(HubCall call) {
        return new HubAudience(HubAudience.Kind.CONNECTIONS, Set.of(call.connection().connectionId()), Set.of());
    }

    /**
     * Records a {@code hub_call} observation event.
     *
     * @param state observation store
     * @param route hub route
     * @param call current invocation
     * @param detail method label
     */
    private static void recordCall(LabState state, String route, HubCall call, String detail) {
        state.recordEvent("hub_call", route, call.connection().connectionId(), userLabel(call.identity()), detail);
    }

    /**
     * Formats the routed user label for diagnostics without leaking claims or tokens.
     *
     * @param identity caller identity
     * @return user ID or {@code anonymous}
     */
    private static String userLabel(HubIdentity identity) {
        return identity.userId().orElse("anonymous");
    }

    /**
     * Consumes an uploaded string stream into a single concatenated result string.
     *
     * @param upload client upload publisher
     * @param call current call context
     * @param state observation store
     * @return completion stage yielding concatenated text
     */
    private static CompletionStage<String> collectConcat(
            Flow.Publisher<String> upload,
            HubCall call,
            LabState state) {
        CompletableFuture<String> future = new CompletableFuture<>();
        StringBuilder sb = new StringBuilder();
        AtomicReference<Flow.Subscription> subRef = new AtomicReference<>();
        CancellationToken.Registration reg = call.cancellation().onCancel(() -> {
            Flow.Subscription s = subRef.get();
            if (s != null) {
                s.cancel();
            }
            future.cancel(false);
        });
        future.whenComplete((ignored, err) -> reg.close());
        upload.subscribe(new Flow.Subscriber<>() {
            /**
             * Requests all uploaded items once subscribed.
             *
             * @param subscription upload subscription
             */
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subRef.set(subscription);
                if (call.cancellation().isCancelled()) {
                    subscription.cancel();
                } else {
                    subscription.request(Long.MAX_VALUE);
                }
            }

            /**
             * Appends one uploaded chunk in arrival order.
             *
             * @param item uploaded string chunk
             */
            @Override
            public void onNext(String item) {
                sb.append(item);
            }

            /**
             * Fails the invocation when the upload source errors.
             *
             * @param throwable upload failure
             */
            @Override
            public void onError(Throwable throwable) {
                future.completeExceptionally(throwable);
            }

            /**
             * Completes the invocation with the concatenated string.
             */
            @Override
            public void onComplete() {
                state.recordEvent("stream_complete", "/testhub",
                    call.connection().connectionId(), userLabel(call.identity()), "StreamingConcat");
                future.complete(sb.toString());
            }
        });
        return future;
    }

    /**
     * Adds demand with saturation at {@link Long#MAX_VALUE}.
     *
     * @param current current accumulated demand
     * @param delta positive requested increment
     * @return saturated sum
     */
    private static long addDemand(AtomicLong current, long delta) {
        while (true) {
            long cur = current.get();
            long next = (Long.MAX_VALUE - cur <= delta) ? Long.MAX_VALUE : cur + delta;
            if (current.compareAndSet(cur, next)) {
                return next;
            }
        }
    }

    /**
     * Single-subscriber publisher immediately signalling {@code onError} before emitting any item
     * for {@code /default#StreamBroken}.
     */
    private static final class BrokenStreamPublisher implements Flow.Publisher<String> {
        /** Creates the broken stream publisher fixture. */
        private BrokenStreamPublisher() {}

        /**
         * Supplies a no-op subscription and immediately signals an error.
         *
         * @param subscriber downstream subscriber
         */
        @Override
        public void subscribe(Flow.Subscriber<? super String> subscriber) {
            Objects.requireNonNull(subscriber, "subscriber");
            subscriber.onSubscribe(new Flow.Subscription() {
                /**
                 * Ignores demand on an already-broken stream.
                 *
                 * @param n requested item count
                 */
                @Override
                public void request(long n) {}

                /** Ignores cancellation on an already-broken stream. */
                @Override
                public void cancel() {}
            });
            subscriber.onError(new IllegalStateException("broken-stream-publisher"));
        }
    }

    /**
     * Demand-driven integer range publisher emitting {@code 0 .. count - 1} for {@code /default#Stream}.
     */
    static final class RangeStreamPublisher implements Flow.Publisher<Integer> {
        /** Total item count to emit. */
        private final int count;
        /** Owning call context. */
        private final HubCall call;
        /** Shared observation store. */
        private final LabState state;
        /** Single-subscriber guard. */
        private final AtomicBoolean subscribed = new AtomicBoolean();

        /**
         * Creates a range publisher for {@code count} items.
         *
         * @param count number of items
         * @param call owning hub call
         * @param state observation store
         */
        RangeStreamPublisher(int count, HubCall call, LabState state) {
            this.count = Math.max(0, count);
            this.call = call;
            this.state = state;
        }

        /**
         * Attaches a single subscriber and drives emission strictly under demand and cancellation.
         *
         * @param subscriber downstream subscriber
         */
        @Override
        public void subscribe(Flow.Subscriber<? super Integer> subscriber) {
            Objects.requireNonNull(subscriber, "subscriber");
            if (!subscribed.compareAndSet(false, true)) {
                subscriber.onSubscribe(new NoOpSubscription());
                subscriber.onError(new IllegalStateException("Single subscriber only"));
                return;
            }
            RangeSubscription sub = new RangeSubscription(subscriber, count, call, state);
            subscriber.onSubscribe(sub);
        }
    }

    /** Serialized demand-driven subscription for {@link RangeStreamPublisher}. */
    private static final class RangeSubscription implements Flow.Subscription {
        /** Downstream subscriber. */
        private final Flow.Subscriber<? super Integer> subscriber;
        /** Total item count. */
        private final int count;
        /** Owning call context. */
        private final HubCall call;
        /** Shared observation store. */
        private final LabState state;
        /** Accumulated subscriber demand. */
        private final AtomicLong demand = new AtomicLong();
        /** Single winner for cancellation, demand failure and completion. */
        private final AtomicBoolean terminated = new AtomicBoolean();
        /** Single-drainer guard. */
        private final AtomicBoolean draining = new AtomicBoolean();
        /** Next integer index to emit. */
        private int nextIndex;
        /** Whether an inter-item delay is pending. */
        private volatile boolean delayPending;
        /** Cooperative cancellation registration. */
        private final CancellationToken.Registration cancelReg;

        /**
         * Initializes the range subscription and wires cooperative cancellation.
         *
         * @param subscriber downstream subscriber
         * @param count item count
         * @param call owning call
         * @param state observation store
         */
        private RangeSubscription(
                Flow.Subscriber<? super Integer> subscriber,
                int count,
                HubCall call,
                LabState state) {
            this.subscriber = subscriber;
            this.count = count;
            this.call = call;
            this.state = state;
            this.cancelReg = call.cancellation().onCancel(this::claimCancellation);
        }

        /**
         * Requests additional items and triggers serialized emission.
         *
         * @param n requested item count
         */
        @Override
        public void request(long n) {
            if (terminated.get()) {
                return;
            }
            if (n <= 0) {
                if (terminated.compareAndSet(false, true)) {
                    cancelReg.close();
                    subscriber.onError(new IllegalArgumentException("Demand must be positive"));
                }
                return;
            }
            addDemand(demand, n);
            drain();
        }

        /** Cancels emission and detaches the token listener on downstream cancellation. */
        @Override
        public void cancel() {
            claimCancellation();
            cancelReg.close();
        }

        /** Records cancellation once, including inline notification before the registration is assigned. */
        private void claimCancellation() {
            if (terminated.compareAndSet(false, true)) {
                state.recordEvent("stream_canceled", "/default",
                    call.connection().connectionId(), userLabel(call.identity()), "Stream:" + count);
            }
        }

        /** Emits at most one item per 5 ms delay step while demand remains positive. */
        private void drain() {
            if (!draining.compareAndSet(false, true)) {
                return;
            }
            try {
                while (true) {
                    if (terminated.get() || delayPending) {
                        return;
                    }
                    if (nextIndex >= count) {
                        if (!terminated.compareAndSet(false, true)) {
                            return;
                        }
                        cancelReg.close();
                        state.recordEvent("stream_complete", "/default",
                            call.connection().connectionId(), userLabel(call.identity()), "Stream:" + count);
                        subscriber.onComplete();
                        return;
                    }
                    if (demand.get() <= 0) {
                        return;
                    }
                    demand.decrementAndGet();
                    int item = nextIndex++;
                    subscriber.onNext(item);
                    if (nextIndex < count && !terminated.get()) {
                        delayPending = true;
                        FIVE_MS_DELAY.execute(() -> {
                            delayPending = false;
                            drain();
                        });
                        return;
                    }
                }
            } finally {
                draining.set(false);
                if (!terminated.get() && !delayPending && (nextIndex >= count || demand.get() > 0)) {
                    drain();
                }
            }
        }
    }

    /**
     * Pass-through {@link Flow.Publisher} wrapper recording upload-to-download stream completion and error events.
     *
     * @param <T> stream element type
     */
    private static final class PassThroughStreamPublisher<T> implements Flow.Publisher<T> {
        /** Upstream upload publisher. */
        private final Flow.Publisher<T> source;
        /** Shared observation store. */
        private final LabState state;
        /** Hub route name. */
        private final String route;
        /** Method label. */
        private final String method;
        /** Owning hub call. */
        private final HubCall call;

        /**
         * Creates an observing pass-through publisher around {@code source}.
         *
         * @param source upstream upload publisher
         * @param state observation store
         * @param route hub route
         * @param method method label
         * @param call owning hub call
         */
        private PassThroughStreamPublisher(
                Flow.Publisher<T> source,
                LabState state,
                String route,
                String method,
                HubCall call) {
            this.source = source;
            this.state = state;
            this.route = route;
            this.method = method;
            this.call = call;
        }

        /**
         * Subscribes to the upstream publisher and forwards all signals faithfully to {@code downstream}.
         *
         * @param downstream downstream subscriber
         */
        @Override
        public void subscribe(Flow.Subscriber<? super T> downstream) {
            Objects.requireNonNull(downstream, "downstream");
            source.subscribe(new Flow.Subscriber<>() {
                /**
                 * Forwards the upstream subscription directly to the downstream subscriber.
                 *
                 * @param subscription upstream subscription
                 */
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    downstream.onSubscribe(subscription);
                }

                /**
                 * Forwards one item downstream.
                 *
                 * @param item streamed item
                 */
                @Override
                public void onNext(T item) {
                    downstream.onNext(item);
                }

                /**
                 * Records error observation and forwards failure downstream.
                 *
                 * @param throwable upstream failure
                 */
                @Override
                public void onError(Throwable throwable) {
                    state.recordEvent("stream_error", route, call.connection().connectionId(),
                        userLabel(call.identity()), method + ":" + throwable.getClass().getSimpleName());
                    downstream.onError(throwable);
                }

                /** Records completion observation and signals downstream completion. */
                @Override
                public void onComplete() {
                    state.recordEvent("stream_complete", route, call.connection().connectionId(),
                        userLabel(call.identity()), method);
                    downstream.onComplete();
                }
            });
        }
    }

    /**
     * Fixed-list {@link Flow.Publisher} emitting elements in order strictly according to demand.
     *
     * @param <T> element type
     */
    private static final class SequenceStreamPublisher<T> implements Flow.Publisher<T> {
        /** Immutable list of items to emit. */
        private final List<T> items;
        /** Cooperative cancellation token. */
        private final CancellationToken cancellation;
        /** Single-subscriber guard. */
        private final AtomicBoolean subscribed = new AtomicBoolean();

        /**
         * Creates a publisher emitting the supplied elements.
         *
         * @param items items to emit
         * @param cancellation call cancellation token
         */
        private SequenceStreamPublisher(List<T> items, CancellationToken cancellation) {
            this.items = List.copyOf(items);
            this.cancellation = cancellation;
        }

        /**
         * Attaches a single subscriber to the fixed item sequence.
         *
         * @param subscriber downstream subscriber
         */
        @Override
        public void subscribe(Flow.Subscriber<? super T> subscriber) {
            Objects.requireNonNull(subscriber, "subscriber");
            if (!subscribed.compareAndSet(false, true)) {
                subscriber.onSubscribe(new NoOpSubscription());
                subscriber.onError(new IllegalStateException("Single subscriber only"));
                return;
            }
            AtomicLong demand = new AtomicLong();
            AtomicBoolean cancelled = new AtomicBoolean();
            AtomicBoolean draining = new AtomicBoolean();
            int[] idx = new int[] { 0 };
            boolean[] done = new boolean[] { false };
            CancellationToken.Registration reg = cancellation.onCancel(() -> cancelled.set(true));

            subscriber.onSubscribe(new Flow.Subscription() {
                /**
                 * Adds demand and drains available items in order.
                 *
                 * @param n positive demand increment
                 */
                @Override
                public void request(long n) {
                    if (cancelled.get() || done[0]) {
                        return;
                    }
                    if (n <= 0) {
                        if (cancelled.compareAndSet(false, true)) {
                            reg.close();
                            subscriber.onError(new IllegalArgumentException("Demand must be positive"));
                        }
                        return;
                    }
                    addDemand(demand, n);
                    drain();
                }

                /** Drains available items in order while rechecking demand after releasing ownership. */
                private void drain() {
                    while (true) {
                        if (!draining.compareAndSet(false, true)) {
                            return;
                        }
                        try {
                            while (!cancelled.get() && !done[0]) {
                                if (idx[0] >= items.size()) {
                                    done[0] = true;
                                    reg.close();
                                    subscriber.onComplete();
                                    return;
                                }
                                if (demand.get() <= 0) {
                                    break;
                                }
                                demand.decrementAndGet();
                                subscriber.onNext(items.get(idx[0]++));
                            }
                        } finally {
                            draining.set(false);
                        }
                        if (cancelled.get() || done[0] || (idx[0] < items.size() && demand.get() <= 0)) {
                            return;
                        }
                    }
                }

                /** Cancels remaining emission. */
                @Override
                public void cancel() {
                    cancelled.set(true);
                    reg.close();
                }
            });
        }
    }

    /**
     * Never-emitting publisher for {@code /testhub#InfiniteStream} that pushes {@code StreamCanceled}
     * to the caller connection once upon cancellation.
     */
    private static final class InfiniteStreamPublisher implements Flow.Publisher<String> {
        /** Owning call context. */
        private final HubCall call;
        /** Observation store. */
        private final LabState state;
        /** Single-subscriber guard. */
        private final AtomicBoolean subscribed = new AtomicBoolean();
        /** Once-only cancellation notification guard. */
        private final AtomicBoolean notified = new AtomicBoolean();

        /**
         * Creates the infinite stream publisher bound to {@code call}.
         *
         * @param call owning hub call
         * @param state observation store
         */
        private InfiniteStreamPublisher(HubCall call, LabState state) {
            this.call = call;
            this.state = state;
        }

        /**
         * Attaches a subscriber and wires both subscription and token cancellation to push {@code StreamCanceled}.
         *
         * @param subscriber downstream subscriber
         */
        @Override
        public void subscribe(Flow.Subscriber<? super String> subscriber) {
            Objects.requireNonNull(subscriber, "subscriber");
            if (!subscribed.compareAndSet(false, true)) {
                subscriber.onSubscribe(new NoOpSubscription());
                subscriber.onError(new IllegalStateException("Single subscriber only"));
                return;
            }
            CancellationToken.Registration reg = call.cancellation().onCancel(this::onCanceled);
            subscriber.onSubscribe(new Flow.Subscription() {
                /**
                 * Accepts demand without emitting items.
                 *
                 * @param n positive demand
                 */
                @Override
                public void request(long n) {
                    if (n <= 0) {
                        reg.close();
                        subscriber.onError(new IllegalArgumentException("Demand must be positive"));
                    }
                }

                /** Handles downstream cancellation and triggers the {@code StreamCanceled} push once. */
                @Override
                public void cancel() {
                    reg.close();
                    onCanceled();
                }
            });
        }

        /** Emits the single {@code StreamCanceled} client push and observation event. */
        private void onCanceled() {
            if (notified.compareAndSet(false, true)) {
                String connId = call.connection().connectionId();
                state.recordEvent("stream_canceled", "/testhub", connId,
                    userLabel(call.identity()), "InfiniteStream");
                call.connection().clients().send(singletonConnection(call), "StreamCanceled", List.of());
            }
        }
    }

    /**
     * Asynchronous barrier-gated publisher for {@code /lab#Gate}, awaiting {@code gate:<i>} and {@code gate:all}
     * before emitting each integer {@code 0 .. count - 1}.
     */
    static final class GateStreamPublisher implements Flow.Publisher<Integer> {
        /** Number of gated items to emit. */
        private final int count;
        /** Owning hub call. */
        private final HubCall call;
        /** Shared barrier and observation state. */
        private final LabState state;
        /** Single-subscriber guard. */
        private final AtomicBoolean subscribed = new AtomicBoolean();

        /**
         * Creates a gated stream publisher for {@code count} items.
         *
         * @param count item count
         * @param call owning call
         * @param state barrier and observation state
         */
        GateStreamPublisher(int count, HubCall call, LabState state) {
            this.count = Math.max(0, count);
            this.call = call;
            this.state = state;
        }

        /**
         * Attaches a single subscriber and wires asynchronous barrier gating.
         *
         * @param subscriber downstream subscriber
         */
        @Override
        public void subscribe(Flow.Subscriber<? super Integer> subscriber) {
            Objects.requireNonNull(subscriber, "subscriber");
            if (!subscribed.compareAndSet(false, true)) {
                subscriber.onSubscribe(new NoOpSubscription());
                subscriber.onError(new IllegalStateException("Single subscriber only"));
                return;
            }
            GateSubscription sub = new GateSubscription(subscriber, count, call, state);
            subscriber.onSubscribe(sub);
        }
    }

    /** Serialized demand- and barrier-driven subscription for {@link GateStreamPublisher}. */
    private static final class GateSubscription implements Flow.Subscription {
        /** Downstream subscriber. */
        private final Flow.Subscriber<? super Integer> subscriber;
        /** Total gated item count. */
        private final int count;
        /** Owning call context. */
        private final HubCall call;
        /** Shared barrier and observation store. */
        private final LabState state;
        /** Accumulated subscriber demand. */
        private final AtomicLong demand = new AtomicLong();
        /** Single winner for cancellation, demand failure and completion. */
        private final AtomicBoolean terminated = new AtomicBoolean();
        /** Single-drainer guard. */
        private final AtomicBoolean draining = new AtomicBoolean();
        /** Next item index. */
        private int index;
        /** Whether an async barrier wait is currently in flight. */
        private volatile boolean barrierPending;
        /** Whether the current index already passed its barriers and awaits demand. */
        private boolean barrierClearedForCurrentIndex;
        /** Cooperative cancellation registration. */
        private final CancellationToken.Registration cancelReg;

        /**
         * Initializes a gated subscription and links call cancellation.
         *
         * @param subscriber downstream subscriber
         * @param count item count
         * @param call owning call
         * @param state shared state
         */
        private GateSubscription(
                Flow.Subscriber<? super Integer> subscriber,
                int count,
                HubCall call,
                LabState state) {
            this.subscriber = subscriber;
            this.count = count;
            this.call = call;
            this.state = state;
            this.cancelReg = call.cancellation().onCancel(this::claimCancellation);
        }

        /**
         * Adds downstream demand and advances gated emission.
         *
         * @param n positive demand increment
         */
        @Override
        public void request(long n) {
            if (terminated.get()) {
                return;
            }
            if (n <= 0) {
                if (terminated.compareAndSet(false, true)) {
                    cancelReg.close();
                    recordDisposed(true);
                    subscriber.onError(new IllegalArgumentException("Demand must be positive"));
                }
                return;
            }
            addDemand(demand, n);
            drain();
        }

        /** Cancels the gated stream and detaches its token listener on downstream cancellation. */
        @Override
        public void cancel() {
            claimCancellation();
            cancelReg.close();
        }

        /** Records cancellation and disposal even if the token fires before registration returns. */
        private void claimCancellation() {
            if (terminated.compareAndSet(false, true)) {
                recordDisposed(true);
            }
        }

        /** Advances barrier waits and emissions strictly serialized. */
        private void drain() {
            if (!draining.compareAndSet(false, true)) {
                return;
            }
            try {
                while (true) {
                    if (terminated.get() || barrierPending) {
                        return;
                    }
                    if (index >= count) {
                        if (!terminated.compareAndSet(false, true)) {
                            return;
                        }
                        cancelReg.close();
                        state.recordEvent("gate_complete", "/lab", call.connection().connectionId(),
                            userLabel(call.identity()), "Gate:" + count);
                        recordDisposed(false);
                        subscriber.onComplete();
                        return;
                    }
                    if (demand.get() <= 0) {
                        return;
                    }
                    if (!barrierClearedForCurrentIndex) {
                        int current = index;
                        CompletableFuture<Void> gateStage = state.waitIfArmedAsync("gate:" + current, call.cancellation())
                            .thenCompose(ignored -> state.waitIfArmedAsync("gate:all", call.cancellation()));
                        if (!gateStage.isDone()) {
                            barrierPending = true;
                            gateStage.whenComplete((ignored, err) -> {
                                if (err != null) {
                                    cancel();
                                    barrierPending = false;
                                } else {
                                    barrierClearedForCurrentIndex = true;
                                    barrierPending = false;
                                    drain();
                                }
                            });
                            return;
                        }
                        if (gateStage.isCompletedExceptionally()) {
                            cancel();
                            return;
                        }
                        barrierClearedForCurrentIndex = true;
                    }
                    if (terminated.get()) {
                        return;
                    }
                    demand.decrementAndGet();
                    int item = index++;
                    barrierClearedForCurrentIndex = false;
                    state.recordEvent("gate_item", "/lab", call.connection().connectionId(),
                        userLabel(call.identity()), Integer.toString(item));
                    subscriber.onNext(item);
                }
            } finally {
                draining.set(false);
                if (!terminated.get() && !barrierPending && (index >= count || demand.get() > 0)) {
                    drain();
                }
            }
        }

        /**
         * Records disposal after the caller wins the terminal transition.
         *
         * @param wasCancelled true if terminated by cancellation
         */
        private void recordDisposed(boolean wasCancelled) {
            String connId = call.connection().connectionId();
            String user = userLabel(call.identity());
            if (wasCancelled) {
                state.recordEvent("gate_canceled", "/lab", connId, user, "Gate:" + count);
            }
            state.recordEvent("gate_disposed", "/lab", connId, user, "Gate:" + count);
        }
    }

    /** Inert subscription returned when rejecting a duplicate subscriber. */
    private static final class NoOpSubscription implements Flow.Subscription {
        /** Creates an inert subscription. */
        private NoOpSubscription() {}

        /**
         * Ignores demand on a rejected subscription.
         *
         * @param n requested count
         */
        @Override
        public void request(long n) {}

        /** Ignores cancellation on a rejected subscription. */
        @Override
        public void cancel() {}
    }
}
