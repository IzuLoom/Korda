package io.github.izuloom.korda.release;

import java.nio.file.Path;
import java.util.List;

/**
 * Single-scenario execution context owned by its opening thread and managed by a
 * {@link ScenarioRunner}.
 *
 * <p>Exactly one of {@link #verifyEach(Check)} or {@link #replay(List, Check)} may run on the
 * opening thread. Both block until drain or deadline and throw {@link AssertionError} on a
 * recorded operation failure. {@link #observe(String, long, String)} and
 * {@link #attachEvidence(String, Path)} accept concurrent callbacks while the context is open.
 * {@link #close()} is idempotent, seals and emits exactly one {@link Evidence} record, and throws
 * {@link AssertionError} on a failed or unused context. Double submission or use after close raises
 * {@link IllegalStateException}. File and sink failures surface as
 * {@link java.io.UncheckedIOException} and prevent success.
 */
public interface ReleaseContext extends AutoCloseable {

    /**
     * Schedules generated deterministic operations once on the opening thread according to the
     * resolved scenario settings, blocking until drain or deadline.
     *
     * @param check thread-safe synchronous callback validating each operation
     * @throws NullPointerException if {@code check} is null
     * @throws IllegalStateException if called off the opening thread, after a previous execution,
     *     or after close
     * @throws AssertionError if any operation fails, times out, or misses required mode or rate
     *     thresholds
     * @throws java.io.UncheckedIOException if writing the execution trace fails
     */
    void verifyEach(Check check);

    /**
     * Schedules the supplied immutable replay timeline once on the opening thread after validating
     * ordering, fixture hashes, and coverage, blocking until drain or deadline.
     *
     * @param inputs nonempty ordered list of replay inputs referencing verified fixtures
     * @param check thread-safe synchronous callback validating each replayed operation
     * @throws NullPointerException if {@code inputs}, any element, or {@code check} is null
     * @throws IllegalArgumentException if {@code inputs} is empty, out of order, or has a
     *     mismatched fixture hash
     * @throws IllegalStateException if called off the opening thread, after a previous execution,
     *     or after close
     * @throws AssertionError if any replayed operation fails or times out
     * @throws java.io.UncheckedIOException if a fixture file cannot be read or trace I/O fails
     */
    void replay(List<Replay> inputs, Check check);

    /**
     * Appends an integral metric sample to the bounded execution trace stream. Safe for concurrent
     * calls from callback workers.
     *
     * @param metric stable metric identifier matching REL-1.1 identifier syntax
     * @param value signed integral measurement value
     * @param unit stable unit token (1 to 128 printable ASCII characters without spaces)
     * @throws NullPointerException if {@code metric} or {@code unit} is null
     * @throws IllegalArgumentException if {@code metric} or {@code unit} is malformed
     * @throws IllegalStateException if this context is closed
     */
    void observe(String metric, long value, String unit);

    /**
     * Immediately snapshots one uniquely named, bounded regular file (at most 16 MiB) through the
     * protected no-follow file reader into this context's private attachment area. Safe for
     * concurrent calls while open.
     *
     * @param name unique attachment identifier matching REL-1.1 identifier syntax
     * @param file regular file path to snapshot without following symbolic links
     * @throws NullPointerException if {@code name} or {@code file} is null
     * @throws IllegalArgumentException if {@code name} is invalid or duplicated, or if {@code file}
     *     is symbolic, non-regular, or oversized
     * @throws IllegalStateException if this context is closed
     * @throws java.io.UncheckedIOException if reading or writing the attachment fails
     */
    void attachEvidence(String name, Path file);

    /**
     * Permanently records a sanitized discrepancy, stops further operation admission, and throws
     * {@link AssertionError}.
     *
     * @param code stable discrepancy code matching REL-1.1 identifier syntax
     * @param detail diagnostic detail text (sanitized and bounded before storage)
     * @throws NullPointerException if {@code code} or {@code detail} is null
     * @throws IllegalArgumentException if {@code code} violates REL-1.1 identifier syntax
     * @throws IllegalStateException if this context is closed
     * @throws AssertionError always thrown after recording the failure
     */
    void fail(String code, String detail);

    /**
     * Idempotently seals this context, emits exactly one {@link Evidence} record to the sink, and
     * releases uncontested permits and resource locks.
     *
     * @throws AssertionError if this context failed or was closed without executing
     *     {@link #verifyEach(Check)} or {@link #replay(List, Check)}
     * @throws java.io.UncheckedIOException if sealing outputs or delivering evidence to the sink
     *     fails
     */
    @Override
    void close();
}
