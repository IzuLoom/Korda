package io.github.izuloom.korda.harness.internal.tool;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.ApprovalMode;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Effect;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.RegisteredTool;
import io.github.izuloom.korda.harness.ToolCodec;
import io.github.izuloom.korda.harness.ToolDefinition;
import io.github.izuloom.korda.harness.ToolHandler;
import io.github.izuloom.korda.harness.ToolKey;
import io.github.izuloom.korda.harness.ToolRegistry;
import io.github.izuloom.korda.harness.ToolSummary;
import io.github.izuloom.korda.harness.internal.CanonicalJson;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.internal.store.ScopeChecks;
import io.github.izuloom.korda.harness.internal.store.StoreCodec;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Thread-safe, freezable host {@link ToolRegistry} enforcing HNS-01 v1 closed-object schema rules,
 * mandatory preparation on effecting or gated tools, atomic freeze semantics, and live authorization
 * on post-freeze resolution.
 *
 * <p>Also supplies a restricted {@link #userFacade()} for {@code Harness.tools()} that rejects
 * registration, freeze, and handler resolution with {@link SecurityException}.</p>
 */
public final class FrozenRegistry implements ToolRegistry {
    private final Object lock = new Object();
    private final Map<ToolKey, RegisteredTool<?, ?>> mutableBindings = new LinkedHashMap<>();
    private final Map<ToolKey, Map<String, Object>> parsedInputSchemas = new LinkedHashMap<>();
    private final Map<ToolKey, Map<String, Object>> parsedOutputSchemas = new LinkedHashMap<>();

    private volatile boolean frozen;
    private volatile Map<ToolKey, RegisteredTool<?, ?>> frozenSnapshot = Map.of();
    private volatile Map<ToolKey, Map<String, Object>> frozenInputSchemas = Map.of();
    private volatile Map<ToolKey, Map<String, Object>> frozenOutputSchemas = Map.of();
    private volatile String catalogDigest = Validation.sha256Hex("[]");

    private volatile Authorizer authorizer;

    /** Creates an empty, unfrozen host {@link ToolRegistry}. */
    public FrozenRegistry() {
        this.frozen = false;
    }

    /**
     * Attaches the live authorization bridge supplied when the harness opens.
     *
     * @param driver trusted agent driver
     * @param clock borrowed UTC clock
     * @param app configured application identifier
     */
    public void attachAuthorizer(AgentDriver driver, Clock clock, String app) {
        this.authorizer = new Authorizer(
                Validation.requireNonNull(driver, "driver"),
                Validation.requireNonNull(clock, "clock"),
                Validation.requireNonBlank(app, "app"));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public <I, O> void register(RegisteredTool<I, O> binding) {
        Validation.requireNonNull(binding, "binding");
        ToolDefinition<I, O> def = binding.definition();
        if (def.effect() != Effect.READ) {
            if (def.approval() == ApprovalMode.NEVER) {
                throw new IllegalArgumentException("WRITE and EXECUTE tools cannot use ApprovalMode.NEVER");
            }
            if (binding.preparation().isEmpty()) {
                throw new IllegalArgumentException("WRITE and EXECUTE tools require ToolPreparation");
            }
        }
        if (def.approval() != ApprovalMode.NEVER && binding.preparation().isEmpty()) {
            throw new IllegalArgumentException("Gated tools require ToolPreparation");
        }
        Map<String, Object> inSchema = validateCodec(def.input(), "input");
        Map<String, Object> outSchema = validateCodec(def.output(), "output");

        synchronized (lock) {
            if (frozen) {
                throw new IllegalStateException("ToolRegistry is already frozen");
            }
            if (mutableBindings.containsKey(def.key())) {
                throw new IllegalArgumentException("Duplicate tool key: " + def.key());
            }
            mutableBindings.put(def.key(), binding);
            parsedInputSchemas.put(def.key(), inSchema);
            parsedOutputSchemas.put(def.key(), outSchema);
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public <I, O> void register(ToolDefinition<I, O> definition, ToolHandler<I, O> handler) {
        Validation.requireNonNull(definition, "definition");
        Validation.requireNonNull(handler, "handler");
        if (definition.effect() != Effect.READ || definition.approval() != ApprovalMode.NEVER) {
            throw new IllegalArgumentException(
                    "Shorthand register(definition, handler) is only allowed for READ tools with ApprovalMode.NEVER");
        }
        register(new RegisteredTool<>(definition, Optional.empty(), handler));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void freeze() {
        synchronized (lock) {
            if (frozen) {
                return;
            }
            List<ToolKey> sortedKeys = new ArrayList<>(mutableBindings.keySet());
            sortedKeys.sort(Comparator
                    .comparing(ToolKey::namespace, ScopeChecks::compareUtf8Unsigned)
                    .thenComparing(ToolKey::name, ScopeChecks::compareUtf8Unsigned)
                    .thenComparing(ToolKey::version, ScopeChecks::compareUtf8Unsigned));
            Map<ToolKey, RegisteredTool<?, ?>> copy = new LinkedHashMap<>();
            Map<ToolKey, Map<String, Object>> inCopy = new LinkedHashMap<>();
            Map<ToolKey, Map<String, Object>> outCopy = new LinkedHashMap<>();
            List<Object> digestEntries = new ArrayList<>();
            for (ToolKey k : sortedKeys) {
                RegisteredTool<?, ?> binding = mutableBindings.get(k);
                copy.put(k, binding);
                inCopy.put(k, parsedInputSchemas.get(k));
                outCopy.put(k, parsedOutputSchemas.get(k));
                ToolDefinition<?, ?> d = binding.definition();
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("key", StoreCodec.encodeToolKey(k));
                entry.put("inputDigest", d.input().schemaDigest());
                entry.put("outputDigest", d.output().schemaDigest());
                entry.put("effect", d.effect().name());
                entry.put("approval", d.approval().name());
                digestEntries.add(entry);
            }
            this.frozenSnapshot = Collections.unmodifiableMap(copy);
            this.frozenInputSchemas = Collections.unmodifiableMap(inCopy);
            this.frozenOutputSchemas = Collections.unmodifiableMap(outCopy);
            this.catalogDigest = Validation.sha256Hex(CanonicalJson.encode(digestEntries));
            this.frozen = true;
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<RegisteredTool<?, ?>> resolve(ToolKey key, CallContext caller) {
        Validation.requireNonNull(key, "key");
        Validation.requireNonNull(caller, "caller");
        if (!frozen) {
            throw new IllegalStateException("ToolRegistry must be frozen before resolve");
        }
        Authorizer auth = this.authorizer;
        CompletionStage<Boolean> permitStage;
        if (auth != null) {
            permitStage = ScopeChecks.checkPermitted(
                    auth.driver(), auth.clock(), "ToolRegistry.resolve", auth.app(), StoreCodec.encodeToolKey(key), caller);
        } else {
            permitStage = CompletableFuture.completedFuture(Boolean.TRUE);
        }
        return permitStage.thenCompose(allowed -> {
            RegisteredTool<?, ?> found = frozenSnapshot.get(key);
            if (!Boolean.TRUE.equals(allowed) || found == null) {
                return ScopeChecks.failedStage("NOT_FOUND", "Tool not found", false, caller.traceId());
            }
            return CompletableFuture.completedFuture(found);
        });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Page<ToolSummary>> list(Cursor cursor, CallContext caller) {
        Validation.requireNonNull(cursor, "cursor");
        Validation.requireNonNull(caller, "caller");
        Authorizer auth = this.authorizer;
        CompletionStage<Boolean> listPermit = auth != null
                ? ScopeChecks.checkPermitted(
                        auth.driver(), auth.clock(), "ToolRegistry.list", auth.app(), Map.of("cursor", cursor.value()), caller)
                : CompletableFuture.completedFuture(Boolean.TRUE);
        return listPermit.thenCompose(allowed -> {
            if (!Boolean.TRUE.equals(allowed)) {
                return ScopeChecks.failedStage("DENIED", "Tool listing denied", false, caller.traceId());
            }
            List<RegisteredTool<?, ?>> all = currentBindingsSnapshot();
            List<CompletableFuture<Optional<ToolSummary>>> checks = new ArrayList<>(all.size());
            for (RegisteredTool<?, ?> rt : all) {
                ToolDefinition<?, ?> d = rt.definition();
                ToolSummary summary = new ToolSummary(
                        d.key(),
                        d.description(),
                        d.input().schemaJson(),
                        d.output().schemaJson(),
                        d.effect(),
                        d.approval());
                if (auth == null) {
                    checks.add(CompletableFuture.completedFuture(Optional.of(summary)));
                } else {
                    checks.add(ScopeChecks.checkPermitted(
                                    auth.driver(),
                                    auth.clock(),
                                    "ToolRegistry.resolve",
                                    auth.app(),
                                    StoreCodec.encodeToolKey(d.key()),
                                    caller)
                            .toCompletableFuture()
                            .thenApply(ok -> Boolean.TRUE.equals(ok) ? Optional.of(summary) : Optional.empty()));
                }
            }
            return CompletableFuture.allOf(checks.toArray(new CompletableFuture<?>[0])).thenApply(v -> {
                List<ToolSummary> permitted = new ArrayList<>();
                for (CompletableFuture<Optional<ToolSummary>> cf : checks) {
                    cf.join().ifPresent(permitted::add);
                }
                return new Page<>(permitted, Optional.empty(), permitted.size());
            });
        });
    }

    /**
     * Returns whether this registry has been frozen.
     *
     * @return {@code true} if frozen
     */
    public boolean isFrozen() {
        return frozen;
    }

    /**
     * Returns the immutable catalog SHA-256 digest computed at freeze time.
     *
     * @return 64-character lowercase hex SHA-256 digest
     */
    public String catalogDigest() {
        if (!frozen) {
            throw new IllegalStateException("ToolRegistry is not frozen");
        }
        return catalogDigest;
    }

    /**
     * Returns the parsed input JSON schema map for a frozen tool key, or {@code null} if absent.
     *
     * @param key tool key
     * @return parsed input schema map or {@code null}
     */
    public Map<String, Object> inputSchema(ToolKey key) {
        return frozenInputSchemas.get(key);
    }

    /**
     * Returns the parsed output JSON schema map for a frozen tool key, or {@code null} if absent.
     *
     * @param key tool key
     * @return parsed output schema map or {@code null}
     */
    public Map<String, Object> outputSchema(ToolKey key) {
        return frozenOutputSchemas.get(key);
    }

    /**
     * Returns a restricted user-facing {@link ToolRegistry} facade suitable for {@code Harness.tools()}.
     *
     * <p>Rejects {@code register}, {@code freeze}, and {@code resolve} with {@link SecurityException}
     * while permitting scoped {@code list}.</p>
     *
     * @return restricted user facade
     */
    public ToolRegistry userFacade() {
        return new RestrictedFacade(this);
    }

    /**
     * Validates a {@link ToolCodec}'s schema dialect and literal SHA-256 digest.
     *
     * @param codec tool codec
     * @param label diagnostic field label
     * @return parsed schema map
     */
    private static Map<String, Object> validateCodec(ToolCodec<?> codec, String label) {
        Validation.requireNonNull(codec, label + " codec");
        String schemaJson = Validation.requireNonNull(codec.schemaJson(), label + " schemaJson");
        String declaredDigest = Validation.requireSha256(codec.schemaDigest(), label + " schemaDigest");
        Map<String, Object> parsed = SchemaValidator.validateSchema(schemaJson);
        String actualDigest = Validation.sha256Hex(schemaJson);
        if (!actualDigest.equals(declaredDigest)) {
            throw new IllegalArgumentException(label + " codec schemaDigest does not match SHA-256 of schemaJson");
        }
        return parsed;
    }

    /**
     * Returns a consistent snapshot list of registered tools in lexical key order.
     *
     * @return ordered bindings
     */
    private List<RegisteredTool<?, ?>> currentBindingsSnapshot() {
        if (frozen) {
            return List.copyOf(frozenSnapshot.values());
        }
        synchronized (lock) {
            return List.copyOf(mutableBindings.values());
        }
    }

    /** Attached runtime authorization context for live resolve/list checks. */
    private record Authorizer(AgentDriver driver, Clock clock, String app) {}

    /** Restricted user-facing facade rejecting host-only mutation and handler resolution operations. */
    private static final class RestrictedFacade implements ToolRegistry {
        private final ToolRegistry delegate;

        /**
         * Wraps {@code delegate} in a restricted public facade.
         *
         * @param delegate underlying tool registry
         */
        private RestrictedFacade(ToolRegistry delegate) {
            this.delegate = delegate;
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public <I, O> void register(RegisteredTool<I, O> binding) {
            throw new SecurityException("Public Harness.tools() facade cannot register tools");
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void freeze() {
            throw new SecurityException("Public Harness.tools() facade cannot freeze the registry");
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public CompletionStage<RegisteredTool<?, ?>> resolve(ToolKey key, CallContext caller) {
            throw new SecurityException("Public Harness.tools() facade cannot resolve tool handlers");
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public <I, O> void register(ToolDefinition<I, O> definition, ToolHandler<I, O> handler) {
            throw new SecurityException("Public Harness.tools() facade cannot register tools");
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public CompletionStage<Page<ToolSummary>> list(Cursor cursor, CallContext caller) {
            return delegate.list(cursor, caller);
        }
    }

    /**
     * Wraps any host-supplied {@link ToolRegistry} in the restricted public facade for {@code Harness.tools()}.
     *
     * @param registry the host-supplied tool registry
     * @return restricted facade rejecting register, freeze, and resolve
     */
    public static ToolRegistry restrict(ToolRegistry registry) {
        Validation.requireNonNull(registry, "registry");
        if (registry instanceof FrozenRegistry fr) {
            return fr.userFacade();
        }
        return new RestrictedFacade(registry);
    }
}
