package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Readable cross-platform output metadata; retaining this shape does not claim Linux denial-capture
 * support. Validation: totalDenials must fit unsigned 64-bit. Preserve path text; ownership of an
 * upstream-retained trace remains the caller's. Values own defensive immutable copies; byte-array
 * inputs and outputs are cloned. Collections preserve order, reject null members and are
 * unmodifiable. No native resource is retained. Immutable values may be freely shared across
 * threads.
 *
 * @param outputPath Native-reported denials report path; the SDK neither reads nor deletes it
 *     implicitly. Returns the immutable component without native access.
 * @param exitCode Native workload exit code. Returns the immutable component without native access.
 * @param totalDenials Unsigned native usize count; exact range 0..18446744073709551615 on the
 *     selected LP64 targets. Returns the immutable component without native access.
 * @param deniedResourcesTruncated Native truncation marker. Returns the immutable component without
 *     native access.
 * @param etlPath Retained trace path, absent when not reported. Returns the immutable component
 *     without native access.
 */
public record CaptureDenialsResult(
    Path outputPath,
    int exitCode,
    BigInteger totalDenials,
    boolean deniedResourcesTruncated,
    Optional<Path> etlPath) {
  /**
   * Creates an immutable value. totalDenials must fit unsigned 64-bit. Preserve path text;
   * ownership of an upstream-retained trace remains the caller's. Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   *
   * @param outputPath Native-reported denials report path; the SDK neither reads nor deletes it
   *     implicitly.
   * @param exitCode Native workload exit code.
   * @param totalDenials Unsigned native usize count; exact range 0..18446744073709551615 on the
   *     selected LP64 targets.
   * @param deniedResourcesTruncated Native truncation marker.
   * @param etlPath Retained trace path, absent when not reported.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public CaptureDenialsResult(
      Path outputPath,
      int exitCode,
      BigInteger totalDenials,
      boolean deniedResourcesTruncated,
      Optional<Path> etlPath) {
    Objects.requireNonNull(outputPath, "outputPath");
    Objects.requireNonNull(totalDenials, "totalDenials");
    Objects.requireNonNull(etlPath, "etlPath");
    Values.path(outputPath);
    etlPath.ifPresent(Values::path);
    if (totalDenials.signum() < 0 || totalDenials.bitLength() > 64)
      throw new IllegalArgumentException("totalDenials outside uint64");
    this.outputPath = outputPath;
    this.exitCode = exitCode;
    this.totalDenials = totalDenials;
    this.deniedResourcesTruncated = deniedResourcesTruncated;
    this.etlPath = etlPath;
  }

  /**
   * Native-reported denials report path; the SDK neither reads nor deletes it implicitly. Returns
   * the immutable component without native access. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public Path outputPath() {
    return outputPath;
  }

  /**
   * Native workload exit code. Returns the immutable component without native access. Values own
   * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public int exitCode() {
    return exitCode;
  }

  /**
   * Unsigned native usize count; exact range 0..18446744073709551615 on the selected LP64 targets.
   * Returns the immutable component without native access. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public BigInteger totalDenials() {
    return totalDenials;
  }

  /**
   * Native truncation marker. Returns the immutable component without native access. Values own
   * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the value described above
   */
  public boolean deniedResourcesTruncated() {
    return deniedResourcesTruncated;
  }

  /**
   * Retained trace path, absent when not reported. Returns the immutable component without native
   * access. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<Path> etlPath() {
    return etlPath;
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
    return other instanceof CaptureDenialsResult that
        && Objects.equals(this.outputPath, that.outputPath)
        && this.exitCode == that.exitCode
        && Objects.equals(this.totalDenials, that.totalDenials)
        && this.deniedResourcesTruncated == that.deniedResourcesTruncated
        && Objects.equals(this.etlPath, that.etlPath);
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
    return Objects.hash(outputPath, exitCode, totalDenials, deniedResourcesTruncated, etlPath);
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
    return "CaptureDenialsResult[redacted]";
  }

  /**
   * Exact native output discriminator captureDenials; not an executable feature promise. Values own
   * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   */
  public static final String TYPE = "captureDenials";

  /**
   * Returns the fixed TYPE discriminator captureDenials without storing a mutable/redundant
   * discriminator component. Values own defensive immutable copies; byte-array inputs and outputs
   * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String type() {
    return TYPE;
  }
}
