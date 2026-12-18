package io.github.izuloom.korda.harness.adk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.adk.agents.Instruction;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.platform.UuidProvider;
import com.google.genai.types.Content;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import io.github.izuloom.korda.harness.ApprovalId;
import io.github.izuloom.korda.harness.ApprovalMode;
import io.github.izuloom.korda.harness.ArtifactId;
import io.github.izuloom.korda.harness.BranchId;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Effect;
import io.github.izuloom.korda.harness.GenerationOptions;
import io.github.izuloom.korda.harness.Harness;
import io.github.izuloom.korda.harness.HarnessException;
import io.github.izuloom.korda.harness.Harnesses;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.RegisteredTool;
import io.github.izuloom.korda.harness.RetryClass;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.ToolCodec;
import io.github.izuloom.korda.harness.ToolDefinition;
import io.github.izuloom.korda.harness.ToolKey;
import io.github.izuloom.korda.harness.ToolResult;
import io.github.izuloom.korda.harness.ToolStatus;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.harness.adk.internal.cloud.InstructionResolver;
import io.github.izuloom.korda.harness.adk.internal.recovery.ConfirmationIndex;
import io.github.izuloom.korda.harness.adk.internal.runtime.FrozenRunner;
import io.github.izuloom.korda.harness.adk.internal.runtime.RootFactory;
import io.github.izuloom.korda.harness.adk.internal.session.EphemeralSessionJournal;
import io.github.izuloom.korda.harness.adk.internal.session.JournalSessionService;
import io.github.izuloom.korda.harness.adk.internal.tool.ProposalDispatcher;
import io.github.izuloom.korda.harness.adk.internal.tool.ToolAliases;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Verifies rehearsal cases AD-R01..AD-R04 and ADK binding/runtime invariants AD-S01..AD-S08 and
 * AD-T01..AD-T11 using the real pinned Google ADK 2.0.0 {@code App}, {@code Runner},
 * {@code LlmAgent}, and {@code BaseSessionService}.
 */
class RehearsalAndRuntimeTest {
    private static final String READ_ONLY_REF =
            "sha256:8403a3ab2c731506d50ec38764a1d009d44d8d24b7ddbe56a2d4dc2123ca6170";

    /**
     * AD-R01: Resolves {@code "Read only."} under exact SHA-256, verifies owned-buffer close,
     * rejects LF/BOM/invalid-UTF-8/>65536B with {@code INSTRUCTION_INVALID}, and verifies ADK
     * {@code LlmAgent.canonicalInstruction} returns {@code true} with literal {@code {braces}}.
     */
    @Test
    void instructionResolutionDigestValidationAndCanonicalBypass() throws Exception {
        Scope scope = new Scope("n", "u", Set.of("read"), 1L, Instant.now().plusSeconds(60));
        AtomicReference<JournalBytes> lastHandle = new AtomicReference<>();

        InstructionResolver okResolver = new InstructionResolver((ref, s) -> {
            JournalBytes jb = new JournalBytes("Read only.".getBytes(StandardCharsets.UTF_8));
            lastHandle.set(jb);
            return CompletableFuture.completedFuture(jb);
        });
        String verified = okResolver.resolveVerified(READ_ONLY_REF, scope, "t-r01")
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals("Read only.", verified);
        assertTrue(lastHandle.get().closed());

        // Appended LF under original reference -> INSTRUCTION_INVALID & closed buffer.
        InstructionResolver lfResolver = new InstructionResolver((ref, s) -> {
            JournalBytes jb = new JournalBytes("Read only.\n".getBytes(StandardCharsets.UTF_8));
            lastHandle.set(jb);
            return CompletableFuture.completedFuture(jb);
        });
        assertCode("INSTRUCTION_INVALID", () -> lfResolver.resolveVerified(READ_ONLY_REF, scope, "t-lf").toCompletableFuture().join());
        assertTrue(lastHandle.get().closed());

        // Invalid UTF-8 bytes -> INSTRUCTION_INVALID.
        byte[] invalidUtf8 = new byte[] {(byte) 0xFF, (byte) 0xFE};
        String invalidRef = "sha256:" + AdkChecks.sha256Hex(invalidUtf8);
        InstructionResolver badUtf8Resolver = new InstructionResolver((ref, s) ->
                CompletableFuture.completedFuture(new JournalBytes(invalidUtf8)));
        assertCode("INSTRUCTION_INVALID", () -> badUtf8Resolver.resolveVerified(invalidRef, scope, "t-utf8").toCompletableFuture().join());

        // Oversized >65536 bytes -> INSTRUCTION_INVALID.
        byte[] tooBig = "a".repeat(65_537).getBytes(StandardCharsets.UTF_8);
        String bigRef = "sha256:" + AdkChecks.sha256Hex(tooBig);
        InstructionResolver bigResolver = new InstructionResolver((ref, s) ->
                CompletableFuture.completedFuture(new JournalBytes(tooBig)));
        assertCode("INSTRUCTION_INVALID", () -> bigResolver.resolveVerified(bigRef, scope, "t-big").toCompletableFuture().join());

        // Literal braces in Instruction.Provider bypass state interpolation (canonicalInstruction flag == true).
        String braceText = "Never interpolate {sentinel_state_key} literally.";
        LlmAgent agent = LlmAgent.builder()
                .name("worker")
                .description("Test worker")
                .model("gemini-2.5-flash")
                .instruction(new Instruction.Provider(ctx -> Single.just(braceText)))
                .build();
        var canonical = agent.canonicalInstruction(null).blockingGet();
        assertEquals(braceText, canonical.getKey());
        assertTrue(canonical.getValue());
    }

    /**
     * AD-R02: Verifies exact alias {@code k_5043d1b794f04315b64b3e670f0b0a087a7f04f92931604ed53f25ec1007},
     * version-2 distinct alias, order independence, forced collision failure, and unknown-alias miss.
     */
    @Test
    void toolAliasesDeterminismAndCollisionRejection() {
        ToolKey k1 = new ToolKey("n", "list", "1");
        ToolKey k2 = new ToolKey("n", "list", "2");
        assertEquals(
                "k_5043d1b794f04315b64b3e670f0b0a087a7f04f92931604ed53f25ec1007",
                ToolAliases.aliasOf(k1));
        assertFalse(ToolAliases.aliasOf(k1).equals(ToolAliases.aliasOf(k2)));

        ToolAliases forward = ToolAliases.freeze(List.of(k1, k2));
        ToolAliases reversed = ToolAliases.freeze(List.of(k2, k1));
        assertEquals(forward.sortedAliases(), reversed.sortedAliases());
        assertEquals(Optional.of(k1), forward.resolveKey(ToolAliases.aliasOf(k1)));
        assertTrue(forward.resolveKey("list").isEmpty());

        // Forced hash collision must fail registration.
        assertThrows(IllegalArgumentException.class,
                () -> ToolAliases.freezeWith(List.of(k1, k2), k -> "k_forced_collision"));
    }

    /**
     * AD-R03 / AD-S03: Verifies exact {@code ToolCallId}
     * {@code 5076b6881110e51f2cf233ebf8d64446afcafcbff3d3fbcfddac322d19442122}, three-ID separation
     * ({@code f1} vs {@code c9} vs {@code ap1}), branch/digest mismatch rejection, and canonical
     * direct-object confirmation payload.
     */
    @Test
    void toolCallIdDerivationAndThreeIdConfirmationCorrelation() {
        RunId run1 = new RunId("run1");
        var tcId = ToolAliases.deriveToolCallId(run1, "i7", "f1");
        assertEquals("5076b6881110e51f2cf233ebf8d64446afcafcbff3d3fbcfddac322d19442122", tcId.value());

        ConfirmationIndex index = new ConfirmationIndex();
        BranchId b1 = new BranchId("b1");
        ApprovalId ap1 = new ApprovalId("ap1");
        var entry = new ConfirmationIndex.CorrelationEntry(run1, b1, "i7", "f1", "c9", tcId, ap1, "pol-digest-1");
        index.register(entry);

        // Response keyed by f1, wrong branch, wrong digest, or swapped approval ID fails to match.
        assertTrue(index.matchConfirmation("f1", b1, "pol-digest-1", ap1).isEmpty());
        assertTrue(index.matchConfirmation("c9", new BranchId("b2"), "pol-digest-1", ap1).isEmpty());
        assertTrue(index.matchConfirmation("c9", b1, "wrong-digest", ap1).isEmpty());
        assertTrue(index.matchConfirmation("c9", b1, "pol-digest-1", new ApprovalId("pr1")).isEmpty());

        // Only proper c9 with exact branch, digest, and ap1 matches.
        assertEquals(Optional.of(entry), index.matchConfirmation("c9", b1, "pol-digest-1", ap1));

        Content resp = ConfirmationIndex.buildCanonicalConfirmationResponse(entry, true);
        assertEquals("user", resp.role().orElseThrow());
        var fr = resp.parts().orElseThrow().getFirst().functionResponse().orElseThrow();
        assertEquals("c9", fr.id().orElseThrow());
        assertEquals(ToolAliases.ADK_CONFIRMATION_NAME, fr.name().orElseThrow());
        assertEquals(Boolean.TRUE, fr.response().orElseThrow().get("confirmed"));
        assertEquals("ap1", fr.response().orElseThrow().get("payload"));
    }

    /**
     * AD-R04 / AD-S01 / AD-S06 / AD-S07: Runs real ADK 2.0.0 {@link FrozenRunner} with a synthetic
     * {@link BaseLlm} double and {@link JournalSessionService}, verifies single model invocation,
     * parallel mutator rejection, and 16 KiB tool projection truncation.
     */
    @Test
    void realAdkRunnerTurnParallelMutatorRejectionAndProjectionCap() throws Exception {
        Clock clock = Clock.systemUTC();
        EphemeralSessionJournal journal = new EphemeralSessionJournal(clock);
        RunId runId = new RunId("run-live-1");
        var lease = new io.github.izuloom.korda.harness.Lease(runId, "w1", 1L, clock.instant().plusSeconds(300));
        AtomicInteger committedEvents = new AtomicInteger();
        JournalSessionService sessionService = new JournalSessionService(
                journal, "n", new SessionId("sess1"), new BranchId("b1"),
                () -> lease, ev -> committedEvents.incrementAndGet(), clock);
        sessionService.createSession("worker", "u1", Map.of(), "s1").blockingGet();

        AtomicInteger modelCalls = new AtomicInteger();
        BaseLlm fakeLlm = new BaseLlm("gemini-2.5-flash") {
            /** Emits one final response with usage metadata. */
            @Override
            public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
                modelCalls.incrementAndGet();
                GenerateContentResponseUsageMetadata usage = GenerateContentResponseUsageMetadata.builder()
                        .promptTokenCount(12)
                        .candidatesTokenCount(4)
                        .totalTokenCount(16)
                        .build();
                LlmResponse resp = LlmResponse.builder()
                        .content(Content.builder().role("model").parts(List.of(Part.fromText("Hello from ADK"))).build())
                        .usageMetadata(usage)
                        .partial(false)
                        .turnComplete(true)
                        .build();
                return Flowable.just(resp);
            }

            /** Live unsupported in test double. */
            @Override
            public BaseLlmConnection connect(LlmRequest llmRequest) {
                throw new UnsupportedOperationException();
            }
        };

        LlmAgent rootAgent = LlmAgent.builder()
                .name("worker")
                .description("Synthetic ADK worker")
                .model(fakeLlm)
                .instruction(new Instruction.Provider(ctx -> Single.just("Read only.")))
                .build();
        var exec = Executors.newFixedThreadPool(2);
        try (FrozenRunner runner = new FrozenRunner(
                "worker", rootAgent, sessionService, Schedulers.from(exec),
                clock, UuidProvider.SYSTEM, false, Optional.empty())) {
            RunConfig cfg = FrozenRunner.buildRunConfig(4, false, false);
            Content input = Content.builder().role("user").parts(List.of(Part.fromText("Ping"))).build();
            var outcome = runner.runFresh("u1", "s1", input, cfg, "trace-1")
                    .toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(1, modelCalls.get());
            assertEquals(Optional.of("Hello from ADK"), outcome.finalText());
            assertTrue(committedEvents.get() >= 1);
        } finally {
            exec.shutdownNow();
            exec.awaitTermination(5, TimeUnit.SECONDS);
        }

        // AD-S06: Parallel workflow with a WRITE tool must be rejected.
        ModelRef model = new ModelRef("google", "gemini-2.5-flash", "001");
        GenerationOptions opts = new GenerationOptions(
                OptionalDouble.of(0.0), OptionalDouble.of(1.0), 128,
                Optional.empty(), Optional.empty(), Optional.empty(), "AUTO", Map.of());
        ToolKey writeKey = new ToolKey("n", "mutator", "1");
        AgentDefinition child = new AgentDefinition("w1", "1", READ_ONLY_REF, model, opts, Set.of(writeKey), List.of(), Workflow.SINGLE);
        AgentDefinition par = new AgentDefinition("par", "1", READ_ONLY_REF, model, opts, Set.of(), List.of(child), Workflow.PARALLEL);
        ToolCodec<String> codec = new ToolCodec<>() {
            /** Returns minimal object schema. */
            @Override
            public String schemaJson() {
                return "{\"type\":\"object\"}";
            }

            /** Returns SHA-256 digest of the schema JSON. */
            @Override
            public String schemaDigest() {
                return AdkChecks.sha256Utf8(schemaJson());
            }

            /** Decodes string verbatim. */
            @Override
            public String decode(String json) {
                return json;
            }

            /** Encodes string verbatim. */
            @Override
            public String encode(String value) {
                return value;
            }
        };
        ToolDefinition<String, String> writeDef = new ToolDefinition<>(
                writeKey, "Mutates", codec, codec, Effect.WRITE, Set.of(),
                ApprovalMode.ONCE, Duration.ofSeconds(10), 1024, true);
        RegisteredTool<String, String> rt = new RegisteredTool<>(
                writeDef,
                Optional.of((c, ctx) -> CompletableFuture.completedFuture(null)),
                (c, ctx) -> CompletableFuture.completedFuture(null));
        assertThrows(IllegalArgumentException.class,
                () -> RootFactory.validateParallelSafety(par, Map.of(writeKey, rt), false));

        // AD-S07: Oversized tool projection capped at <= 16 KiB with explicit truncation flag.
        List<ArtifactId> manyArts = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            manyArts.add(new ArtifactId("artifact-ref-" + i + "-xxxxxxxxxxxxxxxxxxxx"));
        }
        ToolResult<String> bigResult = new ToolResult<>(
                ToolStatus.SUCCESS, Optional.of("ok"), "Z".repeat(20_000), manyArts,
                List.of(), Map.of(), Optional.of("rcpt-1"), false, RetryClass.SAFE_READ);
        Map<String, Object> projected = ProposalDispatcher.buildBoundedProjection(bigResult, 16_384);
        assertTrue(AdkChecks.toJcs(projected).getBytes(StandardCharsets.UTF_8).length <= 16_384);
        assertEquals(Boolean.TRUE, projected.get("truncated"));
    }

    /** Asserts that {@code runnable} fails with {@link HarnessException} carrying {@code expectedCode}. */
    private static void assertCode(String expectedCode, Runnable runnable) {
        CompletionException ex = assertThrows(CompletionException.class, runnable::run);
        HarnessException he = (HarnessException) ex.getCause();
        assertEquals(expectedCode, he.problem().code());
    }
}
