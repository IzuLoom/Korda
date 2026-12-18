package io.github.izuloom.korda.execution.journal;

import io.github.izuloom.korda.execution.ArtifactManifest;
import io.github.izuloom.korda.execution.ArtifactSpec;
import io.github.izuloom.korda.execution.ArtifactStore;
import io.github.izuloom.korda.execution.CallContext;
import io.github.izuloom.korda.execution.Channel;
import io.github.izuloom.korda.execution.ChannelEnd;
import io.github.izuloom.korda.execution.Cleanup;
import io.github.izuloom.korda.execution.Command;
import io.github.izuloom.korda.execution.ExecutionBackend;
import io.github.izuloom.korda.execution.ExecutionId;
import io.github.izuloom.korda.execution.ExecutionMode;
import io.github.izuloom.korda.execution.ExecutionSpec;
import io.github.izuloom.korda.execution.ExitFact;
import io.github.izuloom.korda.execution.InputMode;
import io.github.izuloom.korda.execution.Observation;
import io.github.izuloom.korda.execution.OutputPolicy;
import io.github.izuloom.korda.execution.Overflow;
import io.github.izuloom.korda.execution.ProcessView;
import io.github.izuloom.korda.execution.Recovery;
import io.github.izuloom.korda.execution.ResourceRequest;
import io.github.izuloom.korda.execution.Running;
import io.github.izuloom.korda.execution.ToolRef;
import io.github.izuloom.korda.execution.WorkspaceAccess;
import io.github.izuloom.korda.execution.internal.Validation;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.BlobRef;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.LeaseId;
import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceLease;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Shared fixture builders and controllable fake SPI ports used across execution-api JUnit tests.
 */
public final class TestFixtures {
    /** Baseline target tuple ({@code pc-2}, {@code worker}, {@code i-4}). */
    public static final TargetRef TARGET = new TargetRef("pc-2", "worker", "i-4");

    /** Baseline workspace reference ({@code w-8}, generation {@code 12}). */
    public static final WorkspaceRef WORKSPACE = new WorkspaceRef(TARGET, "w-8", 12L);

    /** Baseline execution identifier ({@code e9}). */
    public static final ExecutionId EXEC_E9 = new ExecutionId("e9");

    /** SHA-256 hex digest of ASCII {@code "abc"}. */
    public static final String ABC_SHA256 =
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    /** Baseline policy digest used across test fixtures. */
    public static final String POLICY_DIGEST = "1".repeat(64);

    /** Baseline evidence digest used across test fixtures. */
    public static final String EVIDENCE_DIGEST = "3".repeat(64);

    /** Baseline tool digest (64 ASCII {@code '2'} characters). */
    public static final String TOOL_DIGEST = "2".repeat(64);

    /** Empty seven-dimension {@link ResourceRequest}. */
    public static final ResourceRequest EMPTY_RESOURCES = new ResourceRequest(
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty());

    /** Prevents instantiation. */
    private TestFixtures() {}

    /**
     * Builds the canonical XA-A 570-byte specification fixture with custom argument order.
     *
     * @param argv ordered command arguments
     * @return validated {@link ExecutionSpec}
     */
    public static ExecutionSpec xaASpec(List<String> argv) {
        return new ExecutionSpec(
                EXEC_E9,
                WORKSPACE,
                new Command(
                        new ToolRef("echo", TOOL_DIGEST),
                        argv,
                        new FileRef(WORKSPACE, Area.WORKSPACE, List.of()),
                        Map.of(),
                        InputMode.CLOSED,
                        Optional.empty()),
                Map.of(
                        new FileRef(WORKSPACE, Area.WORKSPACE, List.of("a.txt")),
                        new BlobRef("sha256", ABC_SHA256, 3L)),
                EMPTY_RESOURCES,
                new OutputPolicy(8_388_608L, Overflow.GAP),
                List.of(new ArtifactSpec(
                        "result",
                        new FileRef(WORKSPACE, Area.ARTIFACTS, List.of("reports", "result.xml")),
                        "application/xml",
                        1024L,
                        true)),
                ExecutionMode.SANDBOX_REQUIRED,
                Duration.ofSeconds(30),
                Duration.ofMinutes(5));
    }

    /**
     * Builds a simple scriptless specification for {@code id} with configurable mode, stdin, and
     * output policy.
     *
     * @param id execution identifier
     * @param workspace target workspace reference
     * @param mode execution trust mode
     * @param stdin stdin mode
     * @param output output policy
     * @param queueTimeout queue wait timeout
     * @param runTimeout active run timeout
     * @return validated {@link ExecutionSpec}
     */
    public static ExecutionSpec simpleSpec(
            ExecutionId id,
            WorkspaceRef workspace,
            ExecutionMode mode,
            InputMode stdin,
            OutputPolicy output,
            Duration queueTimeout,
            Duration runTimeout) {
        return new ExecutionSpec(
                id,
                workspace,
                new Command(
                        new ToolRef("echo", TOOL_DIGEST),
                        List.of("ok"),
                        new FileRef(workspace, Area.WORKSPACE, List.of()),
                        Map.of(),
                        stdin,
                        Optional.empty()),
                Map.of(),
                EMPTY_RESOURCES,
                output,
                List.of(),
                mode,
                queueTimeout,
                runTimeout);
    }

    /**
     * Builds a full-scope caller context for {@code subject} valid for 300 s from {@code now}.
     *
     * @param subject caller subject identifier
     * @param now base UTC instant
     * @param idempotencyKey replay key
     * @return validated {@link CallContext}
     */
    public static CallContext fullContext(String subject, Instant now, String idempotencyKey) {
        return new CallContext(
                subject,
                Set.of("exec:plan", "exec:submit", "exec:read", "exec:raw", "exec:write", "exec:cancel"),
                "tr-1",
                "rq-1",
                now.plusSeconds(300),
                idempotencyKey);
    }

    /** Builds a pair of clean empty {@link ChannelEnd} records for stdout and stderr. */
    public static Map<Channel, ChannelEnd> emptyChannels() {
        ChannelEnd empty = new ChannelEnd(0L, 0L, false, true, Validation.EMPTY_SHA256, Validation.EMPTY_SHA256);
        return Map.of(Channel.STDOUT, empty, Channel.STDERR, empty);
    }

    /** Controllable fake {@link WorkspaceAccess} tracking slot acquisition and close behavior. */
    public static final class StubWorkspaceAccess implements WorkspaceAccess {
        private final Clock utc;
        private volatile boolean failClose;
        private final AtomicInteger openSlots = new AtomicInteger();

        /** Creates a stub workspace access backed by {@code utc}. */
        public StubWorkspaceAccess(Clock utc) {
            this.utc = utc;
        }

        /** Configures whether closing an acquired slot handle throws an exception. */
        public void setFailClose(boolean failClose) {
            this.failClose = failClose;
        }

        /** Returns the number of currently open slot handles. */
        public int openSlots() {
            return openSlots.get();
        }

        /** Returns a live workspace lease bound to {@code ref}. */
        @Override
        public WorkspaceLease current(WorkspaceRef ref, CallContext ctx) {
            return new WorkspaceLease(
                    new LeaseId("a".repeat(64)), ref, "b".repeat(64), Instant.ofEpochMilli(utc.millis()).plusSeconds(600));
        }

        /** Acquires a tracked close-once writer slot handle. */
        @Override
        public AutoCloseable acquireSlot(ExecutionSpec spec, CallContext ctx) {
            openSlots.incrementAndGet();
            return () -> {
                openSlots.decrementAndGet();
                if (failClose) {
                    throw new IllegalStateException("simulated slot close failure");
                }
            };
        }
    }

    /** Minimal no-op {@link ArtifactStore} for non-artifact coordinator tests. */
    public static final class NoopArtifactStore implements ArtifactStore {
        private final Clock utc;

        /** Creates a stub artifact store backed by {@code utc}. */
        public NoopArtifactStore(Clock utc) {
            this.utc = utc;
        }

        /** Returns a synthetic manifest with {@code "abc"} digest. */
        @Override
        public CompletionStage<ArtifactManifest> collect(
                ExecutionId id, ArtifactSpec spec, WorkspaceLease lease, CallContext ctx) {
            return CompletableFuture.completedFuture(new ArtifactManifest(
                    "art-" + spec.name(),
                    1L,
                    id,
                    spec.name(),
                    spec.mediaType(),
                    new BlobRef("sha256", ABC_SHA256, 3L),
                    "test-origin",
                    "auth-art",
                    Instant.ofEpochMilli(utc.millis()).plusSeconds(600),
                    true));
        }

        /** Returns an empty manifest list. */
        @Override
        public CompletionStage<List<ArtifactManifest>> list(ExecutionId id, CallContext ctx) {
            return CompletableFuture.completedFuture(List.of());
        }

        /** Returns an {@code "abc"} byte stream. */
        @Override
        public CompletionStage<InputStream> open(String id, long version, long offset, CallContext ctx) {
            return CompletableFuture.completedFuture(new ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8)));
        }

        /** Returns an {@code "abc"} blob reference. */
        @Override
        public CompletionStage<BlobRef> export(String id, long version, FileRef to, CallContext ctx) {
            return CompletableFuture.completedFuture(new BlobRef("sha256", ABC_SHA256, 3L));
        }

        /** Completes expiration immediately. */
        @Override
        public CompletionStage<Void> expire(String id, long version, CallContext ctx) {
            return CompletableFuture.completedFuture(null);
        }
    }

    /** Controllable fake {@link ExecutionBackend} counting start and recover invocations. */
    public static final class FakeBackend implements ExecutionBackend {
        private final ExecutionMode mode;
        private final AtomicInteger startCount = new AtomicInteger();
        private final AtomicInteger recoverCount = new AtomicInteger();
        private volatile BiFunction<ExecutionSpec, String, CompletionStage<Running>> startHandler;
        private volatile Function<String, CompletionStage<Recovery>> recoverHandler;

        /** Creates a fake backend with fixed {@code mode}. */
        public FakeBackend(ExecutionMode mode, Clock utc) {
            this.mode = mode;
            this.startHandler = (spec, intentId) -> CompletableFuture.completedFuture(
                    instantSuccessRunning(intentId, Instant.ofEpochMilli(utc.millis()), Cleanup.CLEAN));
            this.recoverHandler = intentId -> CompletableFuture.completedFuture(
                    new Recovery(Observation.UNKNOWN, Optional.empty(), Optional.empty(), Cleanup.CLEANUP_PENDING));
        }

        /** Installs a custom start handler. */
        public void onStart(BiFunction<ExecutionSpec, String, CompletionStage<Running>> handler) {
            this.startHandler = handler;
        }

        /** Installs a custom recover handler. */
        public void onRecover(Function<String, CompletionStage<Recovery>> handler) {
            this.recoverHandler = handler;
        }

        /** Returns total number of {@link #start} invocations. */
        public int startCount() {
            return startCount.get();
        }

        /** Returns total number of {@link #recover} invocations. */
        public int recoverCount() {
            return recoverCount.get();
        }

        /** Returns the constant execution mode. */
        @Override
        public ExecutionMode mode() {
            return mode;
        }

        /** Records invocation count and delegates to {@code startHandler}. */
        @Override
        public CompletionStage<Running> start(
                ExecutionSpec spec, WorkspaceLease lease, String intentId, CallContext ctx) {
            startCount.incrementAndGet();
            return startHandler.apply(spec, intentId);
        }

        /** Records invocation count and delegates to {@code recoverHandler}. */
        @Override
        public CompletionStage<Recovery> recover(String intentId) {
            recoverCount.incrementAndGet();
            return recoverHandler.apply(intentId);
        }
    }

    /** Builds a fake {@link Running} process that exits immediately with code 0 and {@code cleanup}. */
    public static Running instantSuccessRunning(String intentId, Instant startedAt, Cleanup cleanup) {
        ProcessView view = new ProcessView(
                "proc-" + intentId,
                Optional.empty(),
                startedAt,
                OptionalLong.of(101L),
                true,
                OptionalInt.empty(),
                OptionalInt.empty());
        return new Running() {
            /** Returns immutable process view. */
            @Override
            public ProcessView view() {
                return view;
            }

            /** Returns null output stream for stdin. */
            @Override
            public OutputStream stdin() {
                return OutputStream.nullOutputStream();
            }

            /** Returns empty stdout stream. */
            @Override
            public InputStream stdout() {
                return InputStream.nullInputStream();
            }

            /** Returns empty stderr stream. */
            @Override
            public InputStream stderr() {
                return InputStream.nullInputStream();
            }

            /** Completes immediately with exit 0. */
            @Override
            public CompletionStage<ExitFact> exit() {
                return CompletableFuture.completedFuture(
                        new ExitFact(OptionalInt.of(0), OptionalInt.empty(), false, false, startedAt.plusMillis(5)));
            }

            /** No-op stop. */
            @Override
            public CompletionStage<Void> stop(Duration grace) {
                return CompletableFuture.completedFuture(null);
            }

            /** Returns configured cleanup status. */
            @Override
            public CompletionStage<Cleanup> finish() {
                return CompletableFuture.completedFuture(cleanup);
            }
        };
    }
}
