package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Client resource budgets and runtime selection; these are design limits, not measured throughput
 * claims. Reject out-of-range counts/capacities, zero/negative durations, duration overflow beyond
 * signed nanoseconds, nonabsolute explicit runtime paths, NUL or malformed UTF-16. Instances are
 * immutable.
 *
 * @param maxActiveProcesses Maximum shared process/lifecycle admission slots, including pending
 *     starts, live children, cleanup-retained work and envelope-only lifecycle calls; default 64,
 *     range 1..4096. Native-query leases use a separate count.
 * @param streamBufferBytes Per-endpoint bounded Java queue capacity; default 262144 bytes, range
 *     4096..16777216.
 * @param drainTimeout Default post-exit output drain limit; default two seconds, positive and
 *     finite.
 * @param closeTimeout Synchronous close observation budget; default five seconds, positive and
 *     finite.
 * @param runtimeDirectory Explicit verified runtime-directory override, otherwise the packaged
 *     runtime selection policy.
 */
public record ClientOptions(
    int maxActiveProcesses,
    int streamBufferBytes,
    Duration drainTimeout,
    Duration closeTimeout,
    Optional<Path> runtimeDirectory) {
  /**
   * Reject out-of-range counts/capacities, zero/negative durations, duration overflow beyond signed
   * nanoseconds, nonabsolute explicit runtime paths, NUL or malformed UTF-16.
   *
   * @param maxActiveProcesses Maximum shared process/lifecycle admission slots, including pending
   *     starts, live children, cleanup-retained work and envelope-only lifecycle calls; default 64,
   *     range 1..4096. Native-query leases use a separate count.
   * @param streamBufferBytes Per-endpoint bounded Java queue capacity; default 262144 bytes, range
   *     4096..16777216.
   * @param drainTimeout Default post-exit output drain limit; default two seconds, positive and
   *     finite.
   * @param closeTimeout Synchronous close observation budget; default five seconds, positive and
   *     finite.
   * @param runtimeDirectory Explicit verified runtime-directory override, otherwise the packaged
   *     runtime selection policy.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws IllegalArgumentException if a resource limit or duration is outside its documented
   *     range or the runtime directory is relative or invalid
   */
  public ClientOptions(
      int maxActiveProcesses,
      int streamBufferBytes,
      Duration drainTimeout,
      Duration closeTimeout,
      Optional<Path> runtimeDirectory) {
    Objects.requireNonNull(drainTimeout, "drainTimeout");
    Objects.requireNonNull(closeTimeout, "closeTimeout");
    Objects.requireNonNull(runtimeDirectory, "runtimeDirectory");
    Values.range(maxActiveProcesses, 1, 4096, "maxActiveProcesses");
    Values.range(streamBufferBytes, 4096, 16777216, "streamBufferBytes");
    Values.duration(drainTimeout);
    Values.duration(closeTimeout);
    runtimeDirectory.ifPresent(path -> {
      Values.path(path);
      if (!path.isAbsolute())
        throw new IllegalArgumentException("Runtime directory must be absolute");
    });
    this.maxActiveProcesses = maxActiveProcesses;
    this.streamBufferBytes = streamBufferBytes;
    this.drainTimeout = drainTimeout;
    this.closeTimeout = closeTimeout;
    this.runtimeDirectory = runtimeDirectory;
  }

  /**
   * Maximum shared process/lifecycle admission slots, including pending starts, live children,
   * cleanup-retained work and envelope-only lifecycle calls; default 64, range 1..4096.
   * Native-query leases use a separate count.
   *
   * @return maximum shared process/lifecycle admission slots, including pending starts, live
   *     children, cleanup-retained work and envelope-only lifecycle calls
   */
  public int maxActiveProcesses() {
    return maxActiveProcesses;
  }

  /**
   * Per-endpoint bounded Java queue capacity; default 262144 bytes, range 4096..16777216.
   *
   * @return per-endpoint bounded Java queue capacity
   */
  public int streamBufferBytes() {
    return streamBufferBytes;
  }

  /**
   * Default post-exit output drain limit; default two seconds, positive and finite.
   *
   * @return default post-exit output drain limit
   */
  public Duration drainTimeout() {
    return drainTimeout;
  }

  /**
   * Synchronous close observation budget; default five seconds, positive and finite.
   *
   * @return synchronous close observation budget
   */
  public Duration closeTimeout() {
    return closeTimeout;
  }

  /**
   * Explicit verified runtime-directory override, otherwise the packaged runtime selection policy.
   *
   * @return the explicit runtime directory, or an empty optional for packaged selection
   */
  public Optional<Path> runtimeDirectory() {
    return runtimeDirectory;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof ClientOptions that
        && this.maxActiveProcesses == that.maxActiveProcesses
        && this.streamBufferBytes == that.streamBufferBytes
        && Objects.equals(this.drainTimeout, that.drainTimeout)
        && Objects.equals(this.closeTimeout, that.closeTimeout)
        && Objects.equals(this.runtimeDirectory, that.runtimeDirectory);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(
        maxActiveProcesses, streamBufferBytes, drainTimeout, closeTimeout, runtimeDirectory);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "ClientOptions[redacted]";
  }

  /**
   * Returns the documented resource defaults; no native load occurs.
   *
   * @return the default client options
   */
  public static ClientOptions defaults() {
    return new ClientOptions(
        64, 262144, Duration.ofSeconds(2), Duration.ofSeconds(5), Optional.empty());
  }

  /**
   * Returns a builder initialized to ClientOptions.defaults().
   *
   * @return a new builder initialized to the default client options
   */
  public static ClientOptions.Builder builder() {
    return new Builder();
  }

  /**
   * Mutable builder for explicitly bounded client options. A builder owns mutable authoring state;
   * build returns an independent immutable snapshot. Reusing a builder never mutates an earlier
   * value. Builder instances are not thread-safe and must be confined or externally synchronized.
   */
  public static final class Builder {
    /**
     * Sets {@code maxActiveProcesses}.
     *
     * @param maxActiveProcesses Maximum shared process/lifecycle admission slots, including pending
     *     starts, live children, cleanup-retained work and envelope-only lifecycle calls; default
     *     64, range 1..4096. Native-query leases use a separate count.
     * @return this builder
     */
    public ClientOptions.Builder maxActiveProcesses(int maxActiveProcesses) {
      this.maxActiveProcesses = maxActiveProcesses;
      return this;
    }

    /**
     * Sets {@code streamBufferBytes}.
     *
     * @param streamBufferBytes Per-endpoint bounded Java queue capacity; default 262144 bytes,
     *     range 4096..16777216.
     * @return this builder
     */
    public ClientOptions.Builder streamBufferBytes(int streamBufferBytes) {
      this.streamBufferBytes = streamBufferBytes;
      return this;
    }

    /**
     * Sets {@code drainTimeout}.
     *
     * @param drainTimeout Default post-exit output drain limit; default two seconds, positive and
     *     finite.
     * @return this builder
     * @throws NullPointerException if {@code drainTimeout} is {@code null}
     */
    public ClientOptions.Builder drainTimeout(Duration drainTimeout) {
      this.drainTimeout = Objects.requireNonNull(drainTimeout);
      return this;
    }

    /**
     * Sets {@code closeTimeout}.
     *
     * @param closeTimeout Synchronous close observation budget; default five seconds, positive and
     *     finite.
     * @return this builder
     * @throws NullPointerException if {@code closeTimeout} is {@code null}
     */
    public ClientOptions.Builder closeTimeout(Duration closeTimeout) {
      this.closeTimeout = Objects.requireNonNull(closeTimeout);
      return this;
    }

    /**
     * Sets {@code runtimeDirectory}.
     *
     * @param runtimeDirectory Explicit verified runtime-directory override, otherwise the packaged
     *     runtime selection policy.
     * @return this builder
     * @throws NullPointerException if {@code runtimeDirectory} is {@code null}
     */
    public ClientOptions.Builder runtimeDirectory(Path runtimeDirectory) {
      this.runtimeDirectory = Optional.of(Objects.requireNonNull(runtimeDirectory));
      return this;
    }

    /**
     * Clears the explicit runtime directory and selects the verified packaged runtime policy.
     *
     * @return this builder
     */
    public ClientOptions.Builder packagedRuntime() {
      runtimeDirectory = Optional.empty();
      return this;
    }

    /**
     * Returns an immutable options value after validating all resource ranges.
     *
     * @return the validated immutable client options
     * @throws IllegalArgumentException if a resource limit or duration is outside its documented
     *     range or the runtime directory is relative or invalid
     */
    public ClientOptions build() {
      return new ClientOptions(
          maxActiveProcesses, streamBufferBytes, drainTimeout, closeTimeout, runtimeDirectory);
    }

    /**
     * Creates a builder initialized to the documented client defaults.
     */
    private Builder() {}

    private int maxActiveProcesses = 64;
    private int streamBufferBytes = 262144;
    private Duration drainTimeout = Duration.ofSeconds(2);
    private Duration closeTimeout = Duration.ofSeconds(5);
    private Optional<Path> runtimeDirectory = Optional.empty();
  }
}
