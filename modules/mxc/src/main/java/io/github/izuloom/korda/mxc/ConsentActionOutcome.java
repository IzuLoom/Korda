package io.github.izuloom.korda.mxc;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Complete request/withdraw action result; NOT_APPLICABLE is a successful Linux result. Validation:
 * Non-null and immutable-value rules apply. Values own defensive immutable copies; byte-array
 * inputs and outputs are cloned. Collections preserve order, reject null members and are
 * unmodifiable. No native resource is retained. Immutable values may be freely shared across
 * threads.
 *
 * @param result Exact action outcome. Returns the immutable component without native access.
 * @param status Complete resulting stored/effective states, reason and co-observed policy. Returns
 *     the immutable component without native access.
 */
public record ConsentActionOutcome(ConsentActionResult result, ConsentStatus status) {
  /**
   * Creates an immutable value. Non-null and immutable-value rules apply. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param result Exact action outcome.
   * @param status Complete resulting stored/effective states, reason and co-observed policy.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public ConsentActionOutcome(ConsentActionResult result, ConsentStatus status) {
    Objects.requireNonNull(result, "result");
    Objects.requireNonNull(status, "status");

    this.result = result;
    this.status = status;
  }

  /**
   * Exact action outcome. Returns the immutable component without native access. Values own
   * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public ConsentActionResult result() {
    return result;
  }

  /**
   * Complete resulting stored/effective states, reason and co-observed policy. Returns the
   * immutable component without native access. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public ConsentStatus status() {
    return status;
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
    return other instanceof ConsentActionOutcome that
        && Objects.equals(this.result, that.result)
        && Objects.equals(this.status, that.status);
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
    return Objects.hash(result, status);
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
    return "ConsentActionOutcome[redacted]";
  }

  /**
   * Returns status().policy() from the same native action response without a second query. Values
   * own defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public TelemetryPolicy policy() {
    return status.policy();
  }
}
