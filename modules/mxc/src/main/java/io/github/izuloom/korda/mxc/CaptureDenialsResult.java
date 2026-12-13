package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Readable cross-platform output metadata; retaining this shape does not claim Linux denial-capture
 * support. totalDenials must fit unsigned 64-bit. Preserve path text; ownership of an
 * upstream-retained trace remains the caller's. Instances are immutable.
 *
 * @param outputPath Native-reported denials report path; the SDK neither reads nor deletes it
 *     implicitly.
 * @param exitCode Native workload exit code.
 * @param totalDenials Unsigned native usize count; exact range 0..18446744073709551615 on the
 *     selected LP64 targets.
 * @param deniedResourcesTruncated Native truncation marker.
 * @param etlPath Retained trace path, absent when not reported.
 */
public record CaptureDenialsResult(
    Path outputPath,
    int exitCode,
    BigInteger totalDenials,
    boolean deniedResourcesTruncated,
    Optional<Path> etlPath) {
  /**
   * totalDenials must fit unsigned 64-bit. Preserve path text; ownership of an upstream-retained
   * trace remains the caller's.
   *
   * @param outputPath Native-reported denials report path; the SDK neither reads nor deletes it
   *     implicitly.
   * @param exitCode Native workload exit code.
   * @param totalDenials Unsigned native usize count; exact range 0..18446744073709551615 on the
   *     selected LP64 targets.
   * @param deniedResourcesTruncated Native truncation marker.
   * @param etlPath Retained trace path, absent when not reported.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws IllegalArgumentException if the denial count does not fit an unsigned 64-bit value or a
   *     supplied path has invalid text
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
   * Native-reported denials report path; the SDK neither reads nor deletes it implicitly.
   *
   * @return native-reported denials report path
   */
  public Path outputPath() {
    return outputPath;
  }

  /**
   * {@return native workload exit code}
   */
  public int exitCode() {
    return exitCode;
  }

  /**
   * Unsigned native usize count; exact range 0..18446744073709551615 on the selected LP64 targets.
   *
   * @return unsigned native usize count
   */
  public BigInteger totalDenials() {
    return totalDenials;
  }

  /**
   * {@return native truncation marker}
   */
  public boolean deniedResourcesTruncated() {
    return deniedResourcesTruncated;
  }

  /**
   * Retained trace path, absent when not reported.
   *
   * @return the retained trace path, or an empty optional when the native output omits it
   */
  public Optional<Path> etlPath() {
    return etlPath;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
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
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(outputPath, exitCode, totalDenials, deniedResourcesTruncated, etlPath);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "CaptureDenialsResult[redacted]";
  }

  /**
   * Exact native output discriminator captureDenials; not an executable feature promise.
   */
  public static final String TYPE = "captureDenials";

  /**
   * Returns the fixed TYPE discriminator captureDenials without storing a mutable/redundant
   * discriminator component.
   *
   * @return the fixed {@code captureDenials} discriminator
   */
  public String type() {
    return TYPE;
  }
}
