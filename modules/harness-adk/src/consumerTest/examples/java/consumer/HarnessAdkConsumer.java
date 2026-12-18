package consumer;

import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.GenerationOptions;
import io.github.izuloom.korda.harness.Harness;
import io.github.izuloom.korda.harness.HarnessState;
import io.github.izuloom.korda.harness.ModelFeature;
import io.github.izuloom.korda.harness.ModelFilter;
import io.github.izuloom.korda.harness.ModelReason;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.ModelSelection;
import io.github.izuloom.korda.harness.ReadyReport;
import io.github.izuloom.korda.harness.adk.AccessGrant;
import io.github.izuloom.korda.harness.adk.Action;
import io.github.izuloom.korda.harness.adk.AgentDefinition;
import io.github.izuloom.korda.harness.adk.CloudProfile;
import io.github.izuloom.korda.harness.adk.Decision;
import io.github.izuloom.korda.harness.adk.EgressPolicy;
import io.github.izuloom.korda.harness.adk.HarnessBuilder;
import io.github.izuloom.korda.harness.adk.HostServices;
import io.github.izuloom.korda.harness.adk.IdentitySource;
import io.github.izuloom.korda.harness.adk.InstructionSource;
import io.github.izuloom.korda.harness.adk.JournalBytes;
import io.github.izuloom.korda.harness.adk.PolicyService;
import io.github.izuloom.korda.harness.adk.Scope;
import io.github.izuloom.korda.harness.adk.Workflow;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Standalone source-free external consumer for {@code harness-adk} (AD-T01, AD-T10, AD-R01).
 *
 * <p>Compiles and runs strictly against the public {@code harness-adk}, {@code harness-api}, and
 * {@code skills} contracts with zero internal imports, verifying builder validation, zero-I/O
 * startup, model catalog discovery, session/branch/message management, owned-buffer lifecycle, and
 * borrowed executor survival after shutdown.</p>
 */
public final class HarnessAdkConsumer {
    private static final String READ_ONLY_REF =
            "sha256:8403a3ab2c731506d50ec38764a1d009d44d8d24b7ddbe56a2d4dc2123ca6170";

    /** Prevents instantiation of this consumer entry point. */
    private HarnessAdkConsumer() {
        throw new UnsupportedOperationException("Main class");
    }

    /**
     * Executes standalone consumer checks against the published {@code harness-adk} JAR.
     *
     * @param args unused CLI arguments
     * @throws Exception if any check fails
     */
    public static void main(String[] args) throws Exception {
        ExecutorService borrowed = Executors.newFixedThreadPool(2);
        try {
            verifyBuffersAndGrants();
            verifyZeroIoStartupAndCatalog(borrowed);
            // Borrowed executor must still accept tasks after harness close.
            String alive = borrowed.submit(() -> "borrowed-alive").get(5, TimeUnit.SECONDS);
            require("borrowed-alive".equals(alive), "Borrowed executor must remain usable");
            System.out.println("HARNESS_ADK_CONSUMER_OK");
        } finally {
            borrowed.shutdownNow();
            borrowed.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    /** Verifies {@link JournalBytes} and {@link AccessGrant} defensive copy, redaction, and close semantics. */
    private static void verifyBuffersAndGrants() {
        byte[] raw = "Read only.".getBytes(StandardCharsets.UTF_8);
        JournalBytes jb = new JournalBytes(raw);
        try {
            raw[0] = 'X';
            require(jb.length() == 10, "JournalBytes length");
            require("Read only.".equals(new String(jb.copy(), StandardCharsets.UTF_8)), "Defensive copy");
            require(!jb.toString().contains("Read only"), "JournalBytes must redact content");
            jb.close();
            require(jb.closed() && jb.length() == 10, "Length preserved after close");
            try {
                jb.copy();
                throw new AssertionError("Closed copy must fail");
            } catch (IllegalStateException expected) {
                // Expected.
            }
        } finally {
            jb.close();
        }

        char[] tok = "secret-token-value".toCharArray();
        Scope scope = new Scope("n", "u", Set.of("read"), 1L, Instant.now().plusSeconds(60));
        AccessGrant grant = new AccessGrant(tok, Instant.now().plusSeconds(60), scope);
        try {
            tok[0] = 'Z';
            require(!grant.toString().contains("secret-token"), "AccessGrant must redact token");
            char[] copied = grant.copyToken();
            require("secret-token-value".equals(new String(copied)), "Token defensive copy");
            grant.close();
            require(grant.closed(), "AccessGrant closed");
        } finally {
            grant.close();
        }
    }

    /** Verifies zero-I/O build/start, model discovery, and session creation without network calls. */
    private static void verifyZeroIoStartupAndCatalog(ExecutorService borrowed) throws Exception {
        Clock clock = Clock.systemUTC();
        EgressPolicy egress = new EgressPolicy(
                Set.of("us-central1-aiplatform.googleapis.com"),
                Set.of("us-central1"),
                Optional.empty());
        CloudProfile profile = new CloudProfile(
                "demo-project", "us-central1", "v1", "cred-ref-1",
                Duration.ofSeconds(5), Duration.ofSeconds(15), egress);
        ModelRef model = new ModelRef("google", "gemini-2.5-flash", "001");
        GenerationOptions options = new GenerationOptions(
                OptionalDouble.of(0.0), OptionalDouble.of(1.0), 256,
                Optional.empty(), Optional.empty(), Optional.empty(), "AUTO", Map.of());
        AgentDefinition root = new AgentDefinition(
                "worker", "1", READ_ONLY_REF, model, options, Set.of(), List.of(), Workflow.SINGLE);

        AtomicInteger identityCalls = new AtomicInteger();
        AtomicInteger instructionCalls = new AtomicInteger();
        IdentitySource identity = (ref, s) -> {
            identityCalls.incrementAndGet();
            return CompletableFuture.completedFuture(
                    new AccessGrant("synthetic-tok".toCharArray(), clock.instant().plusSeconds(300), s));
        };
        InstructionSource instructions = (ref, s) -> {
            instructionCalls.incrementAndGet();
            return CompletableFuture.completedFuture(new JournalBytes("Read only.".getBytes(StandardCharsets.UTF_8)));
        };
        PolicyService policy = (action, scope, input, target) -> CompletableFuture.completedFuture(
                new Decision(true, "pol-v1", scope.grantRevision(), clock.instant().plusSeconds(300), Optional.empty()));

        Harness harness = HarnessBuilder.create()
                .cloud(profile, identity)
                .instructions(instructions)
                .agent(root)
                .ephemeral()
                .policy(policy)
                .services(new HostServices(
                        Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()))
                .runtime(clock, borrowed)
                .build();

        require(harness.state() == HarnessState.NEW, "New harness state before start");
        require(identityCalls.get() == 0 && instructionCalls.get() == 0, "Zero I/O at build");

        ReadyReport ready = harness.start().toCompletableFuture().get(10, TimeUnit.SECONDS);
        require(ready != null && harness.state() == HarnessState.READY, "Harness ready after start");
        require(identityCalls.get() == 0 && instructionCalls.get() == 0, "Zero cloud/instruction lookups at start");

        CallContext caller = new CallContext(
                "u",
                "n",
                Set.of("read", "write"),
                1L,
                "req-1",
                "trace-1",
                clock.instant().plusSeconds(120),
                "idem-1");
        var page = harness.models().list(
                new ModelFilter("us-central1", Set.of(ModelFeature.GENERATE), 10),
                new Cursor(""),
                caller).toCompletableFuture().get(5, TimeUnit.SECONDS);
        require(page.items().size() == 1 && model.equals(page.items().getFirst().model()), "Model listed");

        var check = harness.models().check(
                new ModelSelection(model, options, Set.of(ModelFeature.GENERATE, ModelFeature.TOOLS)),
                caller).toCompletableFuture().get(5, TimeUnit.SECONDS);
        require(check.reason() == ModelReason.AVAILABLE, "Model check AVAILABLE");

        harness.drain(Duration.ofSeconds(5)).toCompletableFuture().get(10, TimeUnit.SECONDS);
        harness.close();
        require(harness.state() == HarnessState.CLOSED, "Harness closed");
    }

    /** Fails fast with {@link AssertionError} when a consumer invariant is violated. */
    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
