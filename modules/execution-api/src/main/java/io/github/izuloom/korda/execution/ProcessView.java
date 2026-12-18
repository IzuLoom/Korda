package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * Immutable target-side process observation snapshot binding an opaque process identity to start
 * time, optional diagnostics, running flag, and mutually exclusive exit evidence.
 *
 * @param processRef opaque target-side process identity token
 * @param parent optional opaque parent process diagnostic reference
 * @param startedAt UTC start instant in whole milliseconds
 * @param pid optional strictly positive OS process identifier (diagnostic only, never sufficient for ownership)
 * @param running {@code true} if the process is currently running
 * @param exitCode optional exit code (absent while {@code running} or if {@code signal} is present)
 * @param signal optional strictly positive termination signal (absent while {@code running} or if {@code exitCode} is present)
 */
public record ProcessView(
        String processRef,
        Optional<String> parent,
        Instant startedAt,
        OptionalLong pid,
        boolean running,
        OptionalInt exitCode,
        OptionalInt signal) {
    /**
     * Validates process identity, timestamps, positive PID/signal diagnostics, and mutual exclusion
     * of running state, exit code, and termination signal.
     *
     * @throws NullPointerException if any component or optional container is null
     * @throws IllegalArgumentException if invariants on {@code running}, {@code pid}, {@code exitCode}, or {@code signal} fail
     */
    public ProcessView {
        Validation.requireOpaqueToken(processRef, "processRef");
        Objects.requireNonNull(parent, "parent");
        parent.ifPresent(p -> Validation.requireOpaqueToken(p, "parent"));
        Validation.requireWholeMillis(startedAt, "startedAt");
        Objects.requireNonNull(pid, "pid");
        if (pid.isPresent() && pid.getAsLong() <= 0L) {
            throw new IllegalArgumentException("pid must be positive");
        }
        Objects.requireNonNull(exitCode, "exitCode");
        Objects.requireNonNull(signal, "signal");
        if (signal.isPresent() && signal.getAsInt() <= 0) {
            throw new IllegalArgumentException("signal must be positive");
        }
        if (running && (exitCode.isPresent() || signal.isPresent())) {
            throw new IllegalArgumentException("running process cannot report exitCode or signal");
        }
        if (exitCode.isPresent() && signal.isPresent()) {
            throw new IllegalArgumentException("exitCode and signal are mutually exclusive");
        }
    }

    /**
     * Renders this process view in redacted form.
     *
     * @return {@code "ProcessView[redacted]"}
     */
    @Override
    public final String toString() {
        return "ProcessView[redacted]";
    }
}
