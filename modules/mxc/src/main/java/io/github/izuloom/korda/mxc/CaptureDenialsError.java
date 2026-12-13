package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.nio.file.Path;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Typed known denial-capture failure metadata, retained for complete output decoding. Instances are
 * immutable.
 *
 * @param message Copied finalization explanation; inspect explicitly because it may contain
 *     sensitive paths.
 * @param etlPath Retained trace file path; no automatic deletion is performed.
 */
public record CaptureDenialsError(String message, Path etlPath) {
  /**
   * Records the finalization error and location of the retained trace.
   *
   * @param message Copied finalization explanation; inspect explicitly because it may contain
   *     sensitive paths.
   * @param etlPath Retained trace file path; no automatic deletion is performed.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws IllegalArgumentException if the message or path text is malformed or too long, or the
   *     path contains NUL
   */
  public CaptureDenialsError(String message, Path etlPath) {
    Objects.requireNonNull(message, "message");
    Objects.requireNonNull(etlPath, "etlPath");
    Values.text(message, true, false);
    Values.path(etlPath);
    this.message = message;
    this.etlPath = etlPath;
  }

  /**
   * Copied finalization explanation; inspect explicitly because it may contain sensitive paths.
   *
   * @return copied finalization explanation
   */
  public String message() {
    return message;
  }

  /**
   * Retained trace file path; no automatic deletion is performed.
   *
   * @return retained trace file path
   */
  public Path etlPath() {
    return etlPath;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof CaptureDenialsError that
        && Objects.equals(this.message, that.message)
        && Objects.equals(this.etlPath, that.etlPath);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(message, etlPath);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "CaptureDenialsError[redacted]";
  }
}
