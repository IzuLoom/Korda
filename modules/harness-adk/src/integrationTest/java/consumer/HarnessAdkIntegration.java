package consumer;

import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.GenerationOptions;
import io.github.izuloom.korda.harness.Harness;
import io.github.izuloom.korda.harness.HarnessState;
import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.MessageDraft;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.Part;
import io.github.izuloom.korda.harness.Role;
import io.github.izuloom.korda.harness.Session;
import io.github.izuloom.korda.harness.SessionFilter;
import io.github.izuloom.korda.harness.SessionSpec;
import io.github.izuloom.korda.harness.SessionState;
import io.github.izuloom.korda.harness.adk.AccessGrant;
import io.github.izuloom.korda.harness.adk.AgentDefinition;
import io.github.izuloom.korda.harness.adk.CloudProfile;
import io.github.izuloom.korda.harness.adk.Decision;
import io.github.izuloom.korda.harness.adk.EgressPolicy;
import io.github.izuloom.korda.harness.adk.HarnessBuilder;
import io.github.izuloom.korda.harness.adk.JournalBytes;
import io.github.izuloom.korda.harness.adk.Workflow;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * External source-free integration consumer for {@code harness-adk} verifying multi-agent workflow
 * assembly, session/branch/message lifecycle, scoped usage readback, and owned worker shutdown.
 */
public final class HarnessAdkIntegration {
    private static final String READ_ONLY_REF =
            "sha256:8403a3ab2c731506d50ec38764a1d009d44d8d24b7ddbe56a2d4dc2123ca6170";

    /** Prevents instantiation of this integration entry point. */
    private HarnessAdkIntegration() {
        throw new UnsupportedOperationException("Main class");
    }

    /**
     * Executes external integration checks against the sealed {@code harness-adk} candidate.
     *
     * @param args unused CLI arguments
     * @throws Exception if any integration check fails
     */
    public static void main(String[] args) throws Exception {
        Clock clock = Clock.systemUTC();
        CloudProfile profile = new CloudProfile(
                "integration-project",
                "us-central1",
                "v1",
                "cred-int",
                Duration.ofSeconds(5),
                Duration.ofSeconds(20),
                new EgressPolicy(
                        Set.of("us-central1-aiplatform.googleapis.com"),
                        Set.of("us-central1"),
                        Optional.empty()));
        ModelRef model = new ModelRef("google", "gemini-2.5-flash", "001");
        GenerationOptions options = new GenerationOptions(
                OptionalDouble.of(0.0), OptionalDouble.of(1.0), 512,
                Optional.empty(), Optional.empty(), Optional.empty(), "AUTO", Map.of());
        AgentDefinition childA = new AgentDefinition(
                "readerA", "1", READ_ONLY_REF, model, options, Set.of(), List.of(), Workflow.SINGLE);
        AgentDefinition childB = new AgentDefinition(
                "readerB", "1", READ_ONLY_REF, model, options, Set.of(), List.of(), Workflow.SINGLE);
        AgentDefinition root = new AgentDefinition(
                "pipeline", "1", READ_ONLY_REF, model, options, Set.of(),
                List.of(childA, childB), Workflow.SEQUENTIAL);

        Harness harness = HarnessBuilder.create()
                .cloud(profile, (ref, scope) -> CompletableFuture.completedFuture(
                        new AccessGrant("int-tok".toCharArray(), clock.instant().plusSeconds(300), scope)))
                .instructions((ref, scope) -> CompletableFuture.completedFuture(
                        new JournalBytes("Read only.".getBytes(StandardCharsets.UTF_8))))
                .agent(root)
                .ephemeral()
                .policy((action, scope, input, target) -> CompletableFuture.completedFuture(
                        new Decision(true, "pol-int", scope.grantRevision(), clock.instant().plusSeconds(300), Optional.empty())))
                .build();
        try {
            var report = harness.start().toCompletableFuture().get(10, TimeUnit.SECONDS);
            require(report != null && harness.state() == HarnessState.READY, "Expected READY");

            CallContext caller = new CallContext(
                    "subj-1",
                    "ns-int",
                    Set.of("read", "write"),
                    1L,
                    "req-int-1",
                    "trace-int-1",
                    clock.instant().plusSeconds(120),
                    "idem-int-1");
            Session session = harness.sessions().create(
                    new SessionSpec("pipeline", "Integration Session", Duration.ofHours(1)), caller)
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            Head head = harness.branches().head(session.defaultBranch(), caller)
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            var msg = harness.messages().append(
                    new MessageDraft(
                            session.defaultBranch(),
                            Role.USER,
                            List.of(new Part.Text("p1", "Hello ADK")),
                            "user"),
                    head,
                    caller).toCompletableFuture().get(5, TimeUnit.SECONDS);
            require(msg.parts().size() == 1
                    && msg.parts().getFirst() instanceof Part.Text tp
                    && "Hello ADK".equals(tp.text()), "Message persisted");

            var listed = harness.sessions().list(
                    new SessionFilter(Optional.of("pipeline"), Set.of(SessionState.ACTIVE), 10),
                    new Cursor(""),
                    caller).toCompletableFuture().get(5, TimeUnit.SECONDS);
            require(listed.items().size() == 1, "Single session listed");

            var summary = harness.usage().session(
                    session.id(),
                    new io.github.izuloom.korda.harness.usage.RollupOptions(
                            true, OptionalLong.empty(), Optional.empty(), Optional.empty()),
                    caller).toCompletableFuture().get(5, TimeUnit.SECONDS);
            require(summary.observedAttempts() == 0, "Zero attempts before model runs");

            harness.drain(Duration.ofSeconds(5)).toCompletableFuture().get(10, TimeUnit.SECONDS);
        } finally {
            harness.close();
        }
        System.out.println("HARNESS_ADK_INTEGRATION_OK");
    }

    /** Fails fast with {@link AssertionError} when a check does not hold. */
    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
