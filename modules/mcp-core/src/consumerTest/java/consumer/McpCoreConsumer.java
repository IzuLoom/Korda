package consumer;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.CancelStatus;
import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.McpValidation;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.Page;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.Progress;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolDirectory;
import io.github.izuloom.korda.mcp.ToolHandler;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.ToolRequest;
import io.github.izuloom.korda.mcp.ToolResult;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Standalone external Java consumer verifying all 19 public types and offline validation paths
 * of {@code io.github.izuloom.korda:mcp-core} across JVM 25, JDK 27, and GraalVM Native Image.
 */
public final class McpCoreConsumer {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";
    private static final String INPUT_ONLY_VERSION =
            "5bf0ba72773bd5e1403e1a2d68e233b249ee2c26191605f1477727621f2c3115";
    private static final String ECHO_VERSION =
            "f3794504b98ce9a525afc4935e84ae7fb7975ea2f6390f06bda2ff62157feac3";
    private static final String NUMBER_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"v\":{\"type\":\"number\"}},"
                    + "\"required\":[\"v\"],\"additionalProperties\":false}";
    private static final String INTEGER_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"v\":{\"type\":\"integer\"}},"
                    + "\"required\":[\"v\"],\"additionalProperties\":false}";

    /** Prevents instantiation of this standalone consumer entry point. */
    private McpCoreConsumer() {}

    /**
     * Executes positive and negative contract scenarios against the published {@code mcp-core} JAR.
     *
     * @param args unused command-line arguments
     * @throws Exception if any contract assertion fails
     */
    public static void main(String[] args) throws Exception {
        verifyEnums();
        ToolDef echoDef = verifyModelsAndImmutability();
        verifyValidationContracts(echoDef);
        verifyNumericAndSizeBoundaries(echoDef);
        verifyServiceInterfaces(echoDef);
        System.out.println("MCP_CORE_CONSUMER_OK:" + Profile.MODERN_20260728.name() + ":" + ECHO_VERSION);
    }

    /** Verifies enum constants, order, and strict lookup semantics across all four enum types. */
    private static void verifyEnums() {
        require(Profile.values().length == 2, "Profile count");
        require(Profile.valueOf("MODERN_20260728") == Profile.MODERN_20260728, "Modern profile");
        require(Profile.valueOf("LEGACY_20251125") == Profile.LEGACY_20251125, "Legacy profile");
        require(Outcome.values().length == 5, "Outcome count");
        require(CancelStatus.values().length == 4, "CancelStatus count");
        require(Decision.values().length == 3, "Decision count");
    }

    /** Verifies record construction, defensive copying, redaction, and boundary rejections. */
    private static ToolDef verifyModelsAndImmutability() throws Exception {
        Set<String> mutableScopes = new HashSet<>();
        mutableScopes.add("read");
        Identity identity = new Identity("d1", "u1", mutableScopes, 2L, Instant.parse("2027-01-01T00:00:00Z"));
        mutableScopes.clear();
        require(identity.scopes().equals(Set.of("read")), "Identity scopes must be snapshotted");
        require("Identity".equals(identity.toString()), "Identity toString must be redacted");

        ToolKey key = new ToolKey("origin-a", "echo", ECHO_VERSION);
        require("ToolKey".equals(key.toString()), "ToolKey toString must be redacted");
        ToolDef def = new ToolDef(key, "Echo tool", ECHO_SCHEMA, Optional.of(ECHO_SCHEMA), true);
        require("ToolDef".equals(def.toString()), "ToolDef toString must be redacted");

        List<ToolDef> mutableDefs = new ArrayList<>();
        mutableDefs.add(def);
        Page<ToolDef> page = new Page<>(mutableDefs, Optional.of("cursor_1"));
        mutableDefs.clear();
        require(page.items().size() == 1, "Page items must be snapshotted");
        require("Page".equals(page.toString()), "Page toString must be redacted");

        byte[] schemaBytes = ECHO_SCHEMA.getBytes(StandardCharsets.UTF_8);
        require(schemaBytes.length == 120, "Echo schema byte length");
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        sha.update(new byte[] {0, 0, 0, (byte) schemaBytes.length});
        sha.update(schemaBytes);
        MessageDigest inputOnly = MessageDigest.getInstance("SHA-256");
        inputOnly.update(new byte[] {0, 0, 0, (byte) schemaBytes.length});
        inputOnly.update(schemaBytes);
        inputOnly.update(new byte[4]);
        require(INPUT_ONLY_VERSION.equals(HexFormat.of().formatHex(inputOnly.digest())), "Input-only schema digest");
        sha.update(new byte[] {0, 0, 0, (byte) schemaBytes.length});
        sha.update(schemaBytes);
        require(ECHO_VERSION.equals(HexFormat.of().formatHex(sha.digest())), "Input and output schema digest");

        Progress progress = new Progress(1L, 0.5d, Optional.of(1.0d), Optional.of("halfway"));
        require(progress.sequence() == 1L && "Progress".equals(progress.toString()), "Progress contract");
        return def;
    }

    /** Verifies offline definition, argument, and result validation including redaction and error codes. */
    private static void verifyValidationContracts(ToolDef echoDef) {
        McpValidation.definition(echoDef);

        ToolRequest okReq = new ToolRequest(
                echoDef.key(), "{\"text\":\"ok\"}", "call-1", "idem-1", Instant.parse("2027-01-01T00:00:00Z"));
        McpValidation.arguments(echoDef, okReq);

        ToolKey wrongKey = new ToolKey("origin-a", "echo", INPUT_ONLY_VERSION);
        ToolRequest wrongVersionReq = new ToolRequest(
                wrongKey, "{\"text\":\"ok\"}", "call-2", "idem-2", Instant.parse("2027-01-01T00:00:00Z"));
        expectFailure("VERSION", () -> McpValidation.arguments(echoDef, wrongVersionReq));
        String padded = new String(okReq.argumentsJson().getBytes(StandardCharsets.UTF_16LE), StandardCharsets.UTF_8);
        expectFailure("BAD_INPUT", () -> McpValidation.arguments(echoDef,
                new ToolRequest(echoDef.key(), padded, "call-nul", "idem-nul", okReq.deadline())));

        String redactedProbe = "redacted-probe-value-12345";
        ToolRequest badInputReq = new ToolRequest(
                echoDef.key(), "{\"text\":\"" + redactedProbe + "\"}", "call-3", "idem-3",
                Instant.parse("2027-01-01T00:00:00Z"));
        McpFailure badInput = expectFailure("BAD_INPUT", () -> McpValidation.arguments(echoDef, badInputReq));
        require(!badInput.getMessage().contains(redactedProbe), "McpFailure must redact arguments");
        require(badInput.getCause() == null, "McpFailure must not expose cause");

        ToolDef refDef = new ToolDef(
                echoDef.key(), "Bad", "{\"type\":\"object\",\"$ref\":\"https://example.invalid/s.json\"}",
                Optional.empty(), false);
        expectFailure("BAD_SCHEMA", () -> McpValidation.definition(refDef));

        ToolResult okResult = new ToolResult(
                Outcome.SUCCESS,
                List.of(new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}")),
                Optional.of("{\"text\":\"ok\"}"),
                Optional.of("rcpt-1"));
        McpValidation.result(echoDef, okResult);

        ToolResult missingStructured = new ToolResult(
                Outcome.SUCCESS,
                List.of(new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}")),
                Optional.empty(),
                Optional.empty());
        expectFailure("BAD_OUTPUT", () -> McpValidation.result(echoDef, missingStructured));
    }

    /** Verifies exact numeric boundary rules and 256 KiB logical result size accounting. */
    private static void verifyNumericAndSizeBoundaries(ToolDef echoDef) {
        ToolKey intKey = new ToolKey("origin-a", "num.int", "1");
        ToolDef intDef = new ToolDef(intKey, "Int", INTEGER_SCHEMA, Optional.empty(), true);
        ToolKey numKey = new ToolKey("origin-a", "num.dec", "1");
        ToolDef numDef = new ToolDef(numKey, "Num", NUMBER_SCHEMA, Optional.empty(), true);
        Instant deadline = Instant.parse("2027-01-01T00:00:00Z");

        McpValidation.definition(intDef);
        McpValidation.definition(numDef);
        McpValidation.arguments(intDef, new ToolRequest(intKey, "{\"v\":1}", "c1", "i1", deadline));
        McpValidation.arguments(intDef, new ToolRequest(intKey, "{\"v\":1.0}", "c2", "i2", deadline));
        McpValidation.arguments(intDef, new ToolRequest(intKey, "{\"v\":1e0}", "c3", "i3", deadline));
        expectFailure("BAD_INPUT", () ->
                McpValidation.arguments(intDef, new ToolRequest(intKey, "{\"v\":1.5}", "c4", "i4", deadline)));
        McpValidation.arguments(numDef, new ToolRequest(numKey, "{\"v\":1.5}", "c5", "i5", deadline));
        expectFailure("BAD_INPUT", () ->
                McpValidation.arguments(numDef, new ToolRequest(numKey, "{\"v\":1e-999}", "c6", "i6", deadline)));
        expectFailure("BAD_INPUT", () ->
                McpValidation.arguments(numDef, new ToolRequest(numKey, "{\"v\":1e309}", "c7", "i7", deadline)));
        expectFailure("BAD_INPUT", () ->
                McpValidation.arguments(
                        numDef, new ToolRequest(numKey, "{\"v\":0.12345678901234567891}", "c8", "i8", deadline)));

        ToolDef noOutDef = new ToolDef(echoDef.key(), "Echo", ECHO_SCHEMA, Optional.empty(), true);
        Block full = new Block("text", "{\"type\":\"text\",\"text\":\"" + "a".repeat(65_536) + "\"}");
        Block exactLast = new Block("text", "{\"type\":\"text\",\"text\":\"" + "a".repeat(65_399) + "\"}");
        Block overLast = new Block("text", "{\"type\":\"text\",\"text\":\"" + "a".repeat(65_400) + "\"}");
        McpValidation.result(noOutDef, new ToolResult(
                Outcome.SUCCESS, List.of(full, full, full, exactLast), Optional.empty(), Optional.empty()));
        expectFailure("BAD_OUTPUT", () -> McpValidation.result(noOutDef, new ToolResult(
                Outcome.SUCCESS, List.of(full, full, full, overLast), Optional.empty(), Optional.empty())));
    }

    /** Verifies consumer implementations of ToolPolicy, ToolDirectory, ToolHandler, and ToolCall. */
    private static void verifyServiceInterfaces(ToolDef echoDef) {
        Identity caller = new Identity("d1", "u1", Set.of("read"), 1L, Instant.parse("2027-01-01T00:00:00Z"));
        ToolPolicy policy = new StaticPolicy(echoDef.key());
        require(policy.visible(caller, echoDef.key()), "Visible tool");

        ToolDirectory directory = new SingleToolDirectory(echoDef, policy);
        Page<ToolDef> page = directory.listFor(caller, Optional.empty());
        require(page.items().size() == 1 && page.next().isEmpty(), "Directory list");
        require(directory.resolve(caller, echoDef.key()).isPresent(), "Directory resolve");

        ToolRequest req = new ToolRequest(
                echoDef.key(), "{\"text\":\"ok\"}", "call-10", "idem-10", Instant.parse("2027-01-01T00:00:00Z"));
        Invocation invocation = new Invocation(caller, "req-10", "trace-10", req);
        require(policy.authorize(invocation).toCompletableFuture().join() == Decision.DENY,
                "Visibility alone must not grant execution");

        ToolHandler handler = new ImmediateEchoHandler();
        ToolCall call = handler.invoke(invocation);
        ToolResult res = call.result().toCompletableFuture().join();
        require(res.outcome() == Outcome.SUCCESS, "ToolCall outcome");
        require(call.cancel().toCompletableFuture().join() == CancelStatus.ALREADY_TERMINAL,
                "Cancel after terminal must return ALREADY_TERMINAL");

        AtomicReference<Throwable> demandError = new AtomicReference<>();
        call.progress().subscribe(new ZeroDemandSubscriber(demandError));
        require(demandError.get() instanceof IllegalArgumentException,
                "Nonpositive demand must fail via onError with IllegalArgumentException");
    }

    /** Asserts that {@code action} throws {@link McpFailure} with the expected code and trace {@code "local"}. */
    private static McpFailure expectFailure(String expectedCode, Runnable action) {
        try {
            action.run();
        } catch (McpFailure failure) {
            require(expectedCode.equals(failure.code()), "Expected " + expectedCode + ", saw " + failure.code());
            require("local".equals(failure.traceId()), "Expected trace local, saw " + failure.traceId());
            return failure;
        }
        throw new AssertionError("Expected McpFailure(" + expectedCode + ")");
    }

    /** Fails fast with {@link AssertionError} when a consumer contract invariant does not hold. */
    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /** Minimal policy double demonstrating visible-but-denied separation. */
    private static final class StaticPolicy implements ToolPolicy {
        private final ToolKey visibleKey;

        /** Creates a policy exposing only {@code visibleKey} while denying execution. */
        private StaticPolicy(ToolKey visibleKey) {
            this.visibleKey = visibleKey;
        }

        /** Returns true only when {@code key} matches the configured visible key. */
        @Override
        public boolean visible(Identity identity, ToolKey key) {
            return visibleKey.equals(key);
        }

        /** Denies execution to confirm visibility never implies authorization. */
        @Override
        public CompletionStage<Decision> authorize(Invocation invocation) {
            return CompletableFuture.completedFuture(Decision.DENY);
        }
    }

    /** Minimal local directory double backed by one immutable definition and policy. */
    private static final class SingleToolDirectory implements ToolDirectory {
        private final ToolDef def;
        private final ToolPolicy policy;

        /** Creates a one-entry directory guarded by {@code policy}. */
        private SingleToolDirectory(ToolDef def, ToolPolicy policy) {
            this.def = def;
            this.policy = policy;
        }

        /** Lists the visible definition or rejects unexpected cursors with {@code BAD_CURSOR}. */
        @Override
        public Page<ToolDef> listFor(Identity identity, Optional<String> cursor) {
            if (cursor.isPresent()) {
                throw new McpFailure("BAD_CURSOR", "local");
            }
            return policy.visible(identity, def.key())
                    ? new Page<>(List.of(def), Optional.empty())
                    : new Page<>(List.of(), Optional.empty());
        }

        /** Resolves the definition by exact key equality and current visibility. */
        @Override
        public Optional<ToolDef> resolve(Identity identity, ToolKey key) {
            return def.key().equals(key) && policy.visible(identity, key)
                    ? Optional.of(def)
                    : Optional.empty();
        }
    }

    /** Minimal nonblocking tool handler double returning a completed echo handle. */
    private static final class ImmediateEchoHandler implements ToolHandler {
        /** Starts a completed echo call handle for {@code invocation}. */
        @Override
        public ToolCall invoke(Invocation invocation) {
            ToolResult result = new ToolResult(
                    Outcome.SUCCESS,
                    List.of(new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}")),
                    Optional.of("{\"text\":\"ok\"}"),
                    Optional.empty());
            return new CompletedToolCall(result);
        }
    }

    /** Minimal completed {@link ToolCall} enforcing single-subscriber and positive-demand rules. */
    private static final class CompletedToolCall implements ToolCall {
        private final CompletionStage<ToolResult> stage;
        private final AtomicBoolean subscribed = new AtomicBoolean();

        /** Creates a terminal handle for {@code result}. */
        private CompletedToolCall(ToolResult result) {
            this.stage = CompletableFuture.completedFuture(result).minimalCompletionStage();
        }

        /** Returns the shared read-only terminal stage. */
        @Override
        public CompletionStage<ToolResult> result() {
            return stage;
        }

        /** Returns a single-subscriber publisher that rejects nonpositive demand via {@code onError}. */
        @Override
        public Flow.Publisher<Progress> progress() {
            return subscriber -> {
                if (!subscribed.compareAndSet(false, true)) {
                    subscriber.onError(new IllegalStateException("Single subscriber only"));
                    return;
                }
                subscriber.onSubscribe(new DemandCheckingSubscription(subscriber));
            };
        }

        /** Reports {@link CancelStatus#ALREADY_TERMINAL} because the call is already complete. */
        @Override
        public CompletionStage<CancelStatus> cancel() {
            return CompletableFuture.completedFuture(CancelStatus.ALREADY_TERMINAL).minimalCompletionStage();
        }
    }

    /** Minimal Flow subscription rejecting nonpositive demand and completing otherwise. */
    private static final class DemandCheckingSubscription implements Flow.Subscription {
        private final Flow.Subscriber<? super Progress> subscriber;
        private final AtomicBoolean terminated = new AtomicBoolean();

        /** Binds this subscription to {@code subscriber}. */
        private DemandCheckingSubscription(Flow.Subscriber<? super Progress> subscriber) {
            this.subscriber = subscriber;
        }

        /** Enforces positive demand or completes cleanly for positive requests. */
        @Override
        public void request(long n) {
            if (!terminated.compareAndSet(false, true)) {
                return;
            }
            if (n <= 0L) {
                subscriber.onError(new IllegalArgumentException("Demand must be positive"));
            } else {
                subscriber.onComplete();
            }
        }

        /** Marks observation cancelled without affecting the underlying call. */
        @Override
        public void cancel() {
            terminated.set(true);
        }
    }

    /** Subscriber double deliberately requesting zero demand to verify error signalling. */
    private static final class ZeroDemandSubscriber implements Flow.Subscriber<Progress> {
        private final AtomicReference<Throwable> errorSink;

        /** Creates a subscriber recording any delivered {@code onError} signal into {@code errorSink}. */
        private ZeroDemandSubscriber(AtomicReference<Throwable> errorSink) {
            this.errorSink = errorSink;
        }

        /** Requests zero elements to verify {@link IllegalArgumentException} error reporting. */
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(0L);
        }

        /** Rejects unexpected progress samples after zero demand. */
        @Override
        public void onNext(Progress item) {
            throw new AssertionError("Unexpected progress item");
        }

        /** Captures the delivered error for verification. */
        @Override
        public void onError(Throwable throwable) {
            errorSink.set(throwable);
        }

        /** Rejects unexpected normal completion after zero demand. */
        @Override
        public void onComplete() {
            throw new AssertionError("Expected error on zero demand");
        }
    }
}
