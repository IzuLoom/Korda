package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Owned bounded capture configuration. byte[] accessors return fresh copies; equality/hash use byte
 * content and toString never prints input. Output limits are 0..2147483639; input length
 * &lt;=16777216; drainTimeout is positive and fits signed nanoseconds. Reject null. Zero output
 * capacity is meaningful: FAIL on any byte or explicit TRUNCATE/discard. Instances are immutable.
 *
 * @param maxStdoutBytes Retained stdout-byte limit in 0..2147483639; default 16777216.
 * @param maxStderrBytes Retained stderr-byte limit in 0..2147483639; default 16777216.
 * @param overflow Default FAIL; TRUNCATE is explicit.
 * @param drainTimeout Positive post-exit drain deadline; default PT2S.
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
   * Output limits are 0..2147483639; input length &lt;=16777216; drainTimeout is positive and fits
   * signed nanoseconds. Reject null. Zero output capacity is meaningful: FAIL on any byte or
   * explicit TRUNCATE/discard.
   *
   * @param maxStdoutBytes Retained stdout-byte limit in 0..2147483639; default 16777216.
   * @param maxStderrBytes Retained stderr-byte limit in 0..2147483639; default 16777216.
   * @param overflow Default FAIL; TRUNCATE is explicit.
   * @param drainTimeout Positive post-exit drain deadline; default PT2S.
   * @param input Defensively copied finite stdin payload, at most 16777216 bytes; default empty
   *     closes stdin immediately.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws IllegalArgumentException if an output limit is outside its range, input exceeds 16 MiB
   *     or the drain timeout is nonpositive or too large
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
   * Retained stdout-byte limit in 0..2147483639; default 16777216.
   *
   * @return retained stdout-byte limit in 0..2147483639
   */
  public int maxStdoutBytes() {
    return maxStdoutBytes;
  }

  /**
   * Retained stderr-byte limit in 0..2147483639; default 16777216.
   *
   * @return retained stderr-byte limit in 0..2147483639
   */
  public int maxStderrBytes() {
    return maxStderrBytes;
  }

  /**
   * Default FAIL; TRUNCATE is explicit.
   *
   * @return the behavior when an output retention limit is reached
   */
  public CaptureOverflow overflow() {
    return overflow;
  }

  /**
   * Positive post-exit drain deadline; default PT2S.
   *
   * @return the output drain deadline after the process exits
   */
  public Duration drainTimeout() {
    return drainTimeout;
  }

  /**
   * Defensively copied finite stdin payload, at most 16777216 bytes; default empty closes stdin
   * immediately. Returns a fresh defensive array copy.
   *
   * @return a new copy of the finite stdin payload
   */
  public byte[] input() {
    return input.clone();
  }

  /**
   * Compares this value to another for structural equality. Array components compare by content.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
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
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(
        maxStdoutBytes, maxStderrBytes, overflow, drainTimeout, Arrays.hashCode(input));
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "CaptureOptions[redacted]";
  }

  /**
   * Returns the documented capture budget with empty input. Mxc.run(request) uses client
   * drainTimeout when constructing its effective default options.
   *
   * @return the default limits and drain budget with empty stdin
   */
  public static CaptureOptions defaults() {
    return new CaptureOptions(
        16777216, 16777216, CaptureOverflow.FAIL, Duration.ofSeconds(2), new byte[0]);
  }

  /**
   * Replaces the copied stdin payload; the caller may mutate its original array afterward. Returns
   * a new immutable value.
   *
   * @param input Replaces the copied stdin payload; the caller may mutate its original array
   *     afterward.
   * @return a new options value with the copied stdin payload
   * @throws NullPointerException if {@code input} is {@code null}
   * @throws IllegalArgumentException if the input exceeds 16 MiB
   */
  public CaptureOptions withInput(byte[] input) {
    return new CaptureOptions(
        this.maxStdoutBytes, this.maxStderrBytes, this.overflow, this.drainTimeout, input);
  }

  /**
   * Replaces only the stdout retained-byte limit. Returns a new immutable value.
   *
   * @param maxStdoutBytes Replaces only the stdout retained-byte limit.
   * @return a new options value with the specified stdout limit
   * @throws IllegalArgumentException if the stdout retention limit is outside its supported range
   */
  public CaptureOptions withMaxStdoutBytes(int maxStdoutBytes) {
    return new CaptureOptions(
        maxStdoutBytes, this.maxStderrBytes, this.overflow, this.drainTimeout, this.input);
  }

  /**
   * Replaces only the stderr retained-byte limit. Returns a new immutable value.
   *
   * @param maxStderrBytes Replaces only the stderr retained-byte limit.
   * @return a new options value with the specified stderr limit
   * @throws IllegalArgumentException if the stderr retention limit is outside its supported range
   */
  public CaptureOptions withMaxStderrBytes(int maxStderrBytes) {
    return new CaptureOptions(
        this.maxStdoutBytes, maxStderrBytes, this.overflow, this.drainTimeout, this.input);
  }

  /**
   * Replaces only overflow behavior. Returns a new immutable value.
   *
   * @param overflow Replaces only overflow behavior.
   * @return a new options value with the specified overflow behavior
   * @throws NullPointerException if {@code overflow} is {@code null}
   */
  public CaptureOptions withOverflow(CaptureOverflow overflow) {
    return new CaptureOptions(
        this.maxStdoutBytes, this.maxStderrBytes, overflow, this.drainTimeout, this.input);
  }

  /**
   * Replaces only the post-exit drain deadline. Returns a new immutable value.
   *
   * @param drainTimeout Replaces only the post-exit drain deadline.
   * @return a new options value with the specified drain deadline
   * @throws NullPointerException if {@code drainTimeout} is {@code null}
   * @throws IllegalArgumentException if the drain timeout is nonpositive or exceeds the signed
   *     nanosecond range
   */
  public CaptureOptions withDrainTimeout(Duration drainTimeout) {
    return new CaptureOptions(
        this.maxStdoutBytes, this.maxStderrBytes, this.overflow, drainTimeout, this.input);
  }
}
