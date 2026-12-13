package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Owned bounded capture configuration. byte[] accessors return fresh copies; equality/hash use byte
 * content and toString never prints input. Validation: Output limits are 0..2147483639; input
 * length &lt;=16777216; drainTimeout is positive and fits signed nanoseconds. Reject null. Zero
 * output capacity is meaningful: FAIL on any byte or explicit TRUNCATE/discard. Values own
 * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve order,
 * reject null members and are unmodifiable. No native resource is retained. Immutable values may be
 * freely shared across threads.
 *
 * @param maxStdoutBytes Retained stdout-byte limit in 0..2147483639; default 16777216. Returns the
 *     immutable component without native access.
 * @param maxStderrBytes Retained stderr-byte limit in 0..2147483639; default 16777216. Returns the
 *     immutable component without native access.
 * @param overflow Default FAIL; TRUNCATE is explicit. Returns the immutable component without
 *     native access.
 * @param drainTimeout Positive post-exit drain deadline; default PT2S. Returns the immutable
 *     component without native access.
 * @param input Defensively copied finite stdin payload, at most 16777216 bytes; default empty
 *     closes stdin immediately. Returns a fresh defensive array copy.
 */
public record CaptureOptions(
    int maxStdoutBytes,
    int maxStderrBytes,
    CaptureOverflow overflow,
    Duration drainTimeout,
    byte[] input) {
  /**
   * Creates an immutable value. Output limits are 0..2147483639; input length &lt;=16777216;
   * drainTimeout is positive and fits signed nanoseconds. Reject null. Zero output capacity is
   * meaningful: FAIL on any byte or explicit TRUNCATE/discard. Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   *
   * @param maxStdoutBytes Retained stdout-byte limit in 0..2147483639; default 16777216.
   * @param maxStderrBytes Retained stderr-byte limit in 0..2147483639; default 16777216.
   * @param overflow Default FAIL; TRUNCATE is explicit.
   * @param drainTimeout Positive post-exit drain deadline; default PT2S.
   * @param input Defensively copied finite stdin payload, at most 16777216 bytes; default empty
   *     closes stdin immediately.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public CaptureOptions(
      int maxStdoutBytes,
      int maxStderrBytes,
      CaptureOverflow overflow,
      Duration drainTimeout,
      byte[] input) {
    Objects.requireNonNull(overflow, "overflow");
    Objects.requireNonNull(drainTimeout, "drainTimeout");
    input = Objects.requireNonNull(input, "input").clone();
    Values.range(maxStdoutBytes, 0, 2147483639, "maxStdoutBytes");
    Values.range(maxStderrBytes, 0, 2147483639, "maxStderrBytes");
    if (input.length > 16777216) throw new IllegalArgumentException("Capture input exceeds limit");
    Values.duration(drainTimeout);
    this.maxStdoutBytes = maxStdoutBytes;
    this.maxStderrBytes = maxStderrBytes;
    this.overflow = overflow;
    this.drainTimeout = drainTimeout;
    this.input = input;
  }

  /**
   * Retained stdout-byte limit in 0..2147483639; default 16777216. Returns the immutable component
   * without native access. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public int maxStdoutBytes() {
    return maxStdoutBytes;
  }

  /**
   * Retained stderr-byte limit in 0..2147483639; default 16777216. Returns the immutable component
   * without native access. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public int maxStderrBytes() {
    return maxStderrBytes;
  }

  /**
   * Default FAIL; TRUNCATE is explicit. Returns the immutable component without native access.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public CaptureOverflow overflow() {
    return overflow;
  }

  /**
   * Positive post-exit drain deadline; default PT2S. Returns the immutable component without native
   * access. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Duration drainTimeout() {
    return drainTimeout;
  }

  /**
   * Defensively copied finite stdin payload, at most 16777216 bytes; default empty closes stdin
   * immediately. Returns a fresh defensive array copy. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public byte[] input() {
    return input.clone();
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
    return other instanceof CaptureOptions that
        && this.maxStdoutBytes == that.maxStdoutBytes
        && this.maxStderrBytes == that.maxStderrBytes
        && Objects.equals(this.overflow, that.overflow)
        && Objects.equals(this.drainTimeout, that.drainTimeout)
        && Arrays.equals(this.input, that.input);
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
        maxStdoutBytes, maxStderrBytes, overflow, drainTimeout, Arrays.hashCode(input));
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
    return "CaptureOptions[redacted]";
  }

  /**
   * Returns the documented capture budget with empty input. Mxc.run(request) uses client
   * drainTimeout when constructing its effective default options. Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   *
   * @return the observed result described above
   */
  public static CaptureOptions defaults() {
    return new CaptureOptions(
        16777216, 16777216, CaptureOverflow.FAIL, Duration.ofSeconds(2), new byte[0]);
  }

  /**
   * Replaces the copied stdin payload; the caller may mutate its original array afterward. Returns
   * a new immutable value. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @param input Replaces the copied stdin payload; the caller may mutate its original array
   *     afterward.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   */
  public CaptureOptions withInput(byte[] input) {
    return new CaptureOptions(
        this.maxStdoutBytes, this.maxStderrBytes, this.overflow, this.drainTimeout, input);
  }

  /**
   * Replaces only the stdout retained-byte limit. Returns a new immutable value. Values own
   * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @param maxStdoutBytes Replaces only the stdout retained-byte limit.
   * @return the observed result described above
   */
  public CaptureOptions withMaxStdoutBytes(int maxStdoutBytes) {
    return new CaptureOptions(
        maxStdoutBytes, this.maxStderrBytes, this.overflow, this.drainTimeout, this.input);
  }

  /**
   * Replaces only the stderr retained-byte limit. Returns a new immutable value. Values own
   * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @param maxStderrBytes Replaces only the stderr retained-byte limit.
   * @return the observed result described above
   */
  public CaptureOptions withMaxStderrBytes(int maxStderrBytes) {
    return new CaptureOptions(
        this.maxStdoutBytes, maxStderrBytes, this.overflow, this.drainTimeout, this.input);
  }

  /**
   * Replaces only overflow behavior. Returns a new immutable value. Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   *
   * @param overflow Replaces only overflow behavior.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   */
  public CaptureOptions withOverflow(CaptureOverflow overflow) {
    return new CaptureOptions(
        this.maxStdoutBytes, this.maxStderrBytes, overflow, this.drainTimeout, this.input);
  }

  /**
   * Replaces only the post-exit drain deadline. Returns a new immutable value. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param drainTimeout Replaces only the post-exit drain deadline.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   */
  public CaptureOptions withDrainTimeout(Duration drainTimeout) {
    return new CaptureOptions(
        this.maxStdoutBytes, this.maxStderrBytes, this.overflow, drainTimeout, this.input);
  }
}
