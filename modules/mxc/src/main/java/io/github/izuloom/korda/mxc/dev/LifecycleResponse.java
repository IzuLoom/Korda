package io.github.izuloom.korda.mxc.dev;

import io.github.izuloom.korda.mxc.config.JsonValue;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Exact Dev lifecycle success envelope. No supported local Bubblewrap/LXC lifecycle is implied by
 * the existence of this type. Instances are immutable.
 *
 * @param body Complete native success-envelope object, preserving all fields with typed JSON
 *     values.
 */
public record LifecycleResponse(JsonValue.ObjectValue body) {
  /**
   * Wraps the complete native lifecycle response envelope.
   *
   * @param body Complete native success-envelope object, preserving all fields with typed JSON
   *     values.
   * @throws NullPointerException if {@code body} is {@code null}
   */
  public LifecycleResponse(JsonValue.ObjectValue body) {
    Objects.requireNonNull(body, "body");

    this.body = body;
  }

  /**
   * Complete native success-envelope object, preserving all fields with typed JSON values.
   *
   * @return the native success envelope, including any unfamiliar fields
   */
  public JsonValue.ObjectValue body() {
    return body;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof LifecycleResponse that && Objects.equals(this.body, that.body);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(body);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "LifecycleResponse[redacted]";
  }
}
