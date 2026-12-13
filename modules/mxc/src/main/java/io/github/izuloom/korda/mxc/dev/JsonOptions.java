package io.github.izuloom.korda.mxc.dev;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Dev invocation permission, independent of stable policy and telemetry. Instances are immutable.
 *
 * @param experimental Explicit independent invocation authorization; never inferred from JSON
 *     version or payload.
 */
public record JsonOptions(boolean experimental) {
  /**
   * Controls whether the native invocation may use experimental behavior.
   *
   * @param experimental Explicit independent invocation authorization; never inferred from JSON
   *     version or payload.
   */
  public JsonOptions(boolean experimental) {

    this.experimental = experimental;
  }

  /**
   * Explicit independent invocation authorization; never inferred from JSON version or payload.
   *
   * @return {@code true} when experimental invocation is explicitly authorized
   */
  public boolean experimental() {
    return experimental;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof JsonOptions that && this.experimental == that.experimental;
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(experimental);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "JsonOptions[redacted]";
  }

  /**
   * Returns experimental false.
   *
   * @return options with experimental invocation disabled
   */
  public static JsonOptions defaults() {
    return new JsonOptions(false);
  }
}
