package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Client resource budgets and runtime selection; these are design limits, not measured throughput
 * claims. Validation: Reject out-of-range counts/capacities, zero/negative durations, duration
 * overflow beyond signed nanoseconds, nonabsolute explicit runtime paths, NUL or malformed UTF-16.
 * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
 * preserve order, reject null members and are unmodifiable. No native resource is retained.
 * Immutable values may be freely shared across threads.
 *
 * @param maxActiveProcesses Maximum shared process/lifecycle admission slots, including pending
 *     starts, live children, cleanup-retained work and envelope-only lifecycle calls; default 64,
 *     range 1..4096. Native-query leases use a separate count. Returns the immutable component
 *     without native access.
 * @param streamBufferBytes Per-endpoint bounded Java queue capacity; default 262144 bytes, range
 *     4096..16777216. Returns the immutable component without native access.
 * @param drainTimeout Default post-exit output drain limit; default two seconds, positive and
 *     finite. Returns the immutable component without native access.
 * @param closeTimeout Synchronous close observation budget; default five seconds, positive and
 *     finite. Returns the immutable component without native access.
 * @param runtimeDirectory Explicit verified runtime-directory override, otherwise the packaged
 *     runtime selection policy. Returns the immutable component without native access.
 */
public record ClientOptions(
    int maxActiveProcesses,
    int streamBufferBytes,
    Duration drainTimeout,
    Duration closeTimeout,
    Optional<Path> runtimeDirectory) {
  /**
   * Creates an immutable value. Reject out-of-range counts/capacities, zero/negative durations,
   * duration overflow beyond signed nanoseconds, nonabsolute explicit runtime paths, NUL or
   * malformed UTF-16. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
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
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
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
   * Native-query leases use a separate count. Returns the immutable component without native
   * access. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public int maxActiveProcesses() {
    return maxActiveProcesses;
  }

  /**
   * Per-endpoint bounded Java queue capacity; default 262144 bytes, range 4096..16777216. Returns
   * the immutable component without native access. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public int streamBufferBytes() {
    return streamBufferBytes;
  }

  /**
   * Default post-exit output drain limit; default two seconds, positive and finite. Returns the
   * immutable component without native access. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public Duration drainTimeout() {
    return drainTimeout;
  }

  /**
   * Synchronous close observation budget; default five seconds, positive and finite. Returns the
   * immutable component without native access. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public Duration closeTimeout() {
    return closeTimeout;
  }

  /**
   * Explicit verified runtime-directory override, otherwise the packaged runtime selection policy.
   * Returns the immutable component without native access. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public Optional<Path> runtimeDirectory() {
    return runtimeDirectory;
  }

  /**
   * Uses structural value equality; arrays compare by content. Null and another type compare false.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @param other Compared object, including null.
   * @return the value described above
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
   * Returns the structural hash corresponding to equals, using array content where applicable.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public int hashCode() {
    return Objects.hash(
        maxActiveProcesses, streamBufferBytes, drainTimeout, closeTimeout, runtimeDirectory);
  }

  /**
   * Returns a diagnostic type/shape summary without environment values, input/output bytes, JSON
   * contents or raw native messages. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String toString() {
    return "ClientOptions[redacted]";
  }

  /**
   * Returns the documented resource defaults; no native load occurs. Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   *
   * @return the observed result described above
   */
  public static ClientOptions defaults() {
    return new ClientOptions(
        64, 262144, Duration.ofSeconds(2), Duration.ofSeconds(5), Optional.empty());
  }

  /**
   * Returns a builder initialized to ClientOptions.defaults(). Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   *
   * @return the observed result described above
   */
  public static ClientOptions.Builder builder() {
    return new Builder();
  }

  /**
   * Mutable builder for explicitly bounded client options. Validation: Non-null and immutable-value
   * rules apply. A builder owns mutable authoring state; build returns an independent immutable
   * snapshot. Reusing a builder never mutates an earlier value. Builder instances are not
   * thread-safe and must be confined or externally synchronized.
   */
  public static final class Builder {
    /**
     * Sets maxActiveProcesses. Maximum shared process/lifecycle admission slots, including pending
     * starts, live children, cleanup-retained work and envelope-only lifecycle calls; default 64,
     * range 1..4096. Native-query leases use a separate count. A builder owns mutable authoring
     * state; build returns an independent immutable snapshot. Reusing a builder never mutates an
     * earlier value. Builder instances are not thread-safe and must be confined or externally
     * synchronized.
     *
     * @param maxActiveProcesses Maximum shared process/lifecycle admission slots, including pending
     *     starts, live children, cleanup-retained work and envelope-only lifecycle calls; default
     *     64, range 1..4096. Native-query leases use a separate count.
     * @return the observed result described above
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ClientOptions.Builder maxActiveProcesses(int maxActiveProcesses) {
      this.maxActiveProcesses = maxActiveProcesses;
      return this;
    }

    /**
     * Sets streamBufferBytes. Per-endpoint bounded Java queue capacity; default 262144 bytes, range
     * 4096..16777216. A builder owns mutable authoring state; build returns an independent
     * immutable snapshot. Reusing a builder never mutates an earlier value. Builder instances are
     * not thread-safe and must be confined or externally synchronized.
     *
     * @param streamBufferBytes Per-endpoint bounded Java queue capacity; default 262144 bytes,
     *     range 4096..16777216.
     * @return the observed result described above
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ClientOptions.Builder streamBufferBytes(int streamBufferBytes) {
      this.streamBufferBytes = streamBufferBytes;
      return this;
    }

    /**
     * Sets drainTimeout. Default post-exit output drain limit; default two seconds, positive and
     * finite. A builder owns mutable authoring state; build returns an independent immutable
     * snapshot. Reusing a builder never mutates an earlier value. Builder instances are not
     * thread-safe and must be confined or externally synchronized.
     *
     * @param drainTimeout Default post-exit output drain limit; default two seconds, positive and
     *     finite.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ClientOptions.Builder drainTimeout(Duration drainTimeout) {
      this.drainTimeout = Objects.requireNonNull(drainTimeout);
      return this;
    }

    /**
     * Sets closeTimeout. Synchronous close observation budget; default five seconds, positive and
     * finite. A builder owns mutable authoring state; build returns an independent immutable
     * snapshot. Reusing a builder never mutates an earlier value. Builder instances are not
     * thread-safe and must be confined or externally synchronized.
     *
     * @param closeTimeout Synchronous close observation budget; default five seconds, positive and
     *     finite.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ClientOptions.Builder closeTimeout(Duration closeTimeout) {
      this.closeTimeout = Objects.requireNonNull(closeTimeout);
      return this;
    }

    /**
     * Sets runtimeDirectory. Explicit verified runtime-directory override, otherwise the packaged
     * runtime selection policy. A builder owns mutable authoring state; build returns an
     * independent immutable snapshot. Reusing a builder never mutates an earlier value. Builder
     * instances are not thread-safe and must be confined or externally synchronized.
     *
     * @param runtimeDirectory Explicit verified runtime-directory override, otherwise the packaged
     *     runtime selection policy.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ClientOptions.Builder runtimeDirectory(Path runtimeDirectory) {
      this.runtimeDirectory = Optional.of(Objects.requireNonNull(runtimeDirectory));
      return this;
    }

    /**
     * Clears the explicit runtime directory and selects the verified packaged runtime policy. A
     * builder owns mutable authoring state; build returns an independent immutable snapshot.
     * Reusing a builder never mutates an earlier value. Builder instances are not thread-safe and
     * must be confined or externally synchronized.
     *
     * @return the observed result described above
     */
    public ClientOptions.Builder packagedRuntime() {
      runtimeDirectory = Optional.empty();
      return this;
    }

    /**
     * Returns an immutable options value after validating all resource ranges. A builder owns
     * mutable authoring state; build returns an independent immutable snapshot. Reusing a builder
     * never mutates an earlier value. Builder instances are not thread-safe and must be confined or
     * externally synchronized.
     *
     * @return the observed result described above
     */
    public ClientOptions build() {
      return new ClientOptions(
          maxActiveProcesses, streamBufferBytes, drainTimeout, closeTimeout, runtimeDirectory);
    }

    private Builder() {}

    private int maxActiveProcesses = 64;
    private int streamBufferBytes = 262144;
    private Duration drainTimeout = Duration.ofSeconds(2);
    private Duration closeTimeout = Duration.ofSeconds(5);
    private Optional<Path> runtimeDirectory = Optional.empty();
  }
}
