package io.github.izuloom.korda.harness.adk;

import java.util.concurrent.CompletionStage;

/**
 * Trusted host-owned resolver for immutable system instruction text pinned by
 * {@link AgentDefinition#instructionRef()}.
 *
 * <p>The adapter resolves instruction bytes only on admitted runs (never during construction or
 * startup), verifies exact UTF-8 without BOM, byte bounds ({@code 1..65536}), and SHA-256 digest
 * equality against {@code instructionRef}, and always closes the returned {@link JournalBytes}
 * handle on success, denial, validation failure, or cancellation.</p>
 */
public interface InstructionSource {
    /**
     * Resolves the immutable instruction payload identified by {@code instructionRef} for {@code scope}.
     *
     * @param instructionRef pinned {@code sha256:<64 lowercase hex>} instruction digest reference
     * @param scope immutable authenticated caller scope
     * @return stage completing with an owned {@link JournalBytes} buffer containing UTF-8 text
     */
    CompletionStage<JournalBytes> resolve(String instructionRef, Scope scope);
}
