package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.config.JsonValue;
import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Complete output metadata with typed known fields and explicit forward-compatible extensions; no
 * security input uses this escape hatch. Instances are immutable.
 *
 * @param captureDenials Typed known denial-capture output; normally absent in this Linux baseline.
 * @param captureDenialsError Typed known finalization failure; normally absent in this Linux
 *     baseline.
 * @param extensions Unknown output fields retained exactly as immutable JSON values.
 */
public record ExecutionMetadata(
    Optional<CaptureDenialsResult> captureDenials,
    Optional<CaptureDenialsError> captureDenialsError,
    Map<String, JsonValue> extensions) {
  /**
   * Combines the typed denial-capture fields with a snapshot of additional JSON fields.
   *
   * @param captureDenials Typed known denial-capture output; normally absent in this Linux
   *     baseline.
   * @param captureDenialsError Typed known finalization failure; normally absent in this Linux
   *     baseline.
   * @param extensions Unknown output fields retained exactly as immutable JSON values.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   */
  public ExecutionMetadata(
      Optional<CaptureDenialsResult> captureDenials,
      Optional<CaptureDenialsError> captureDenialsError,
      Map<String, JsonValue> extensions) {
    Objects.requireNonNull(captureDenials, "captureDenials");
    Objects.requireNonNull(captureDenialsError, "captureDenialsError");
    extensions = Values.immutableMap(extensions);

    this.captureDenials = captureDenials;
    this.captureDenialsError = captureDenialsError;
    this.extensions = extensions;
  }

  /**
   * Typed known denial-capture output; normally absent in this Linux baseline.
   *
   * @return typed known denial-capture output
   */
  public Optional<CaptureDenialsResult> captureDenials() {
    return captureDenials;
  }

  /**
   * Typed known finalization failure; normally absent in this Linux baseline.
   *
   * @return typed known finalization failure
   */
  public Optional<CaptureDenialsError> captureDenialsError() {
    return captureDenialsError;
  }

  /**
   * {@return unknown output fields retained exactly as immutable JSON values}
   */
  public Map<String, JsonValue> extensions() {
    return extensions;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof ExecutionMetadata that
        && Objects.equals(this.captureDenials, that.captureDenials)
        && Objects.equals(this.captureDenialsError, that.captureDenialsError)
        && Objects.equals(this.extensions, that.extensions);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(captureDenials, captureDenialsError, extensions);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "ExecutionMetadata[redacted]";
  }
}
