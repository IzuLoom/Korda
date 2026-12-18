package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.ExecutionCodec;
import java.util.Objects;

/**
 * Deterministic canonical digest functions for execution-api specifications.
 */
public final class ExecutionDigests {
    /** Prevents instantiation of this stateless digest utility. */
    private ExecutionDigests() {
        throw new UnsupportedOperationException();
    }

    /**
     * Computes the lowercase 64-character hexadecimal SHA-256 digest over the canonical
     * {@code execution/spec/1} framed representation of {@code spec}.
     *
     * <p>No I/O, wall clock, ambient host state, or caller credentials participate in the digest.
     *
     * @param spec validated execution specification
     * @return 64-character lowercase hexadecimal SHA-256 digest
     * @throws NullPointerException if {@code spec} is null
     */
    public static String spec(ExecutionSpec spec) {
        Objects.requireNonNull(spec, "spec");
        return ExecutionCodec.sha256Hex(ExecutionCodec.encodeSpec(spec));
    }
}
