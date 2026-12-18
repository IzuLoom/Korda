package io.github.izuloom.korda.harness.adk.internal.cloud;

import io.github.izuloom.korda.harness.adk.InstructionSource;
import io.github.izuloom.korda.harness.adk.JournalBytes;
import io.github.izuloom.korda.harness.adk.Scope;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import java.nio.charset.CharacterCodingException;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Resolves pinned {@code sha256:<64 hex>} instruction references through a borrowed
 * {@link InstructionSource}, enforcing strict UTF-8 without BOM, byte cap ({@code 1..65536}),
 * non-blank content, exact SHA-256 verification, and deterministic {@link JournalBytes#close()}
 * on every success, validation failure, denial, or cancellation path.
 */
public final class InstructionResolver {
    private final InstructionSource source;

    /**
     * Creates a resolver wrapping a borrowed {@link InstructionSource}.
     *
     * @param source borrowed trusted host instruction source
     */
    public InstructionResolver(InstructionSource source) {
        this.source = AdkChecks.requireNonNull(source, "source");
    }

    /**
     * Resolves and verifies the immutable instruction text referenced by {@code instructionRef}.
     *
     * @param instructionRef pinned {@code sha256:<64 lowercase hex>} reference
     * @param scope freshly authorized caller scope
     * @param traceId correlation trace identifier for safe failure reporting
     * @return stage completing with the exact verified UTF-8 instruction string, or failing with
     *     {@code INSTRUCTION_INVALID}
     */
    public CompletionStage<String> resolveVerified(String instructionRef, Scope scope, String traceId) {
        AdkChecks.requireInstructionRef(instructionRef, "instructionRef");
        AdkChecks.requireNonNull(scope, "scope");
        String expectedHex = instructionRef.substring("sha256:".length());
        CompletableFuture<String> out = new CompletableFuture<>();
        CompletionStage<JournalBytes> stage;
        try {
            stage = source.resolve(instructionRef, scope);
        } catch (Throwable t) {
            out.completeExceptionally(AdkChecks.failure(
                    "INSTRUCTION_INVALID", "Instruction source rejected lookup", false, traceId));
            return out;
        }
        if (stage == null) {
            out.completeExceptionally(AdkChecks.failure(
                    "INSTRUCTION_INVALID", "Instruction source returned null stage", false, traceId));
            return out;
        }
        stage.whenComplete((bytesHandle, err) -> {
            if (bytesHandle != null) {
                try (JournalBytes owned = bytesHandle) {
                    if (out.isCancelled() || err != null) {
                        if (!out.isDone()) {
                            out.completeExceptionally(AdkChecks.failure(
                                    "INSTRUCTION_INVALID", "Instruction resolution failed", false, traceId));
                        }
                        return;
                    }
                    int len = owned.length();
                    if (len < 1 || len > AdkChecks.MAX_INSTRUCTION_BYTES) {
                        out.completeExceptionally(AdkChecks.failure(
                                "INSTRUCTION_INVALID", "Instruction length outside 1..65536 bytes", false, traceId));
                        return;
                    }
                    byte[] copy = owned.copy();
                    try {
                        if (copy.length != len || copy.length > AdkChecks.MAX_INSTRUCTION_BYTES) {
                            out.completeExceptionally(AdkChecks.failure(
                                    "INSTRUCTION_INVALID", "Instruction size invalid", false, traceId));
                            return;
                        }
                        String actualHex = AdkChecks.sha256Hex(copy);
                        if (!actualHex.equals(expectedHex)) {
                            out.completeExceptionally(AdkChecks.failure(
                                    "INSTRUCTION_INVALID", "Instruction digest mismatch", false, traceId));
                            return;
                        }
                        String decoded = AdkChecks.decodeStrictUtf8(copy, true);
                        if (decoded.isBlank()) {
                            out.completeExceptionally(AdkChecks.failure(
                                    "INSTRUCTION_INVALID", "Instruction text is blank", false, traceId));
                            return;
                        }
                        out.complete(decoded);
                    } catch (CharacterCodingException | IllegalArgumentException ex) {
                        out.completeExceptionally(AdkChecks.failure(
                                "INSTRUCTION_INVALID", "Instruction bytes are not valid UTF-8 without BOM", false, traceId));
                    } finally {
                        Arrays.fill(copy, (byte) 0);
                    }
                } catch (Throwable t) {
                    if (!out.isDone()) {
                        out.completeExceptionally(AdkChecks.failure(
                                "INSTRUCTION_INVALID", "Instruction validation error", false, traceId));
                    }
                }
                return;
            }
            if (!out.isDone()) {
                out.completeExceptionally(AdkChecks.failure(
                        "INSTRUCTION_INVALID", "Instruction unavailable", false, traceId));
            }
        });
        return out;
    }
}
