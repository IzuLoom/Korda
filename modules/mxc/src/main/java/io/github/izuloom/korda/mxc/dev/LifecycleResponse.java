package io.github.izuloom.korda.mxc.dev;

import io.github.izuloom.korda.mxc.config.JsonValue;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Exact Dev lifecycle success envelope. No supported local Bubblewrap/LXC lifecycle is implied by
 * the existence of this type. Validation: Non-null and immutable-value rules apply. Values own
 * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve order,
 * reject null members and are unmodifiable. No native resource is retained. Immutable values may be
 * freely shared across threads.
 *
 * @param body Complete native success-envelope object, preserving all fields with typed JSON
 *     values. Returns the immutable component without native access.
 */
public record LifecycleResponse(JsonValue.ObjectValue body) {
  /**
   * Creates an immutable value. Non-null and immutable-value rules apply. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param body Complete native success-envelope object, preserving all fields with typed JSON
   *     values.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public LifecycleResponse(JsonValue.ObjectValue body) {
    Objects.requireNonNull(body, "body");

    this.body = body;
  }

  /**
   * Complete native success-envelope object, preserving all fields with typed JSON values. Returns
   * the immutable component without native access. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public JsonValue.ObjectValue body() {
    return body;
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
    return other instanceof LifecycleResponse that && Objects.equals(this.body, that.body);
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
    return Objects.hash(body);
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
    return "LifecycleResponse[redacted]";
  }
}
