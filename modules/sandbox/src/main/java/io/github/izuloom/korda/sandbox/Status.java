package io.github.izuloom.korda.sandbox;

import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable lifecycle observation for a {@link SandboxLease}.
 *
 * <p>Process identity and exit records appear only after observation, and {@code warnings} carry
 * only stable sanitized codes.
 *
 * @param sandboxId opaque identifier of the sandbox lease
 * @param phase current committed lifecycle phase
 * @param workspace bound workspace identity and generation
 * @param expiresAt UTC millisecond instant of the hard lease deadline
 * @param processRef optional target-scoped opaque process reference once confirmed active
 * @param exit optional observed terminal process exit
 * @param warnings immutable list of stable sanitized warning codes
 */
public record Status(
        String sandboxId,
        Phase phase,
        WorkspaceRef workspace,
        Instant expiresAt,
        Optional<String> processRef,
        Optional<Exit> exit,
        List<String> warnings) {

    /**
     * Validates identifiers, timestamps, optional process reference, and defensively copies
     * {@code warnings}.
     *
     * @throws NullPointerException if any component or warning element is null
     * @throws IllegalArgumentException if any identifier, timestamp, or warning code is invalid
     */
    public Status {
        SandboxValidation.requireId(sandboxId, "sandboxId");
        Objects.requireNonNull(phase, "phase");
        Objects.requireNonNull(workspace, "workspace");
        SandboxValidation.requireWholeMillis(expiresAt, "expiresAt");
        Objects.requireNonNull(processRef, "processRef");
        if (processRef.isPresent()) {
            SandboxValidation.requireId(processRef.get(), "processRef");
        }
        Objects.requireNonNull(exit, "exit");
        warnings = SandboxValidation.validateAndCopyCodeList(warnings, "warnings");
    }

    /**
     * Renders this status observation in redacted form.
     *
     * @return {@code "Status[redacted]"}
     */
    @Override
    public final String toString() {
        return "Status[redacted]";
    }
}
