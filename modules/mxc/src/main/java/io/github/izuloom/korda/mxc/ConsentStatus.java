package io.github.izuloom.korda.mxc;

import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Complete C ABI status response: separate stored/effective consent states, optional reason and
 * co-observed policy. Validation: Non-null and immutable-value rules apply. Values own defensive
 * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
 * null members and are unmodifiable. No native resource is retained. Immutable values may be freely
 * shared across threads.
 *
 * @param storedState Stored native consent state. Returns the immutable component without native
 *     access.
 * @param effectiveState Effective state after native record/version checks. Returns the immutable
 *     component without native access.
 * @param reason Absent when no ineffective-state reason is reported. Returns the immutable
 *     component without native access.
 * @param policy Administrative policy captured in the same native status response. Returns the
 *     immutable component without native access.
 */
public record ConsentStatus(
    ConsentState storedState,
    ConsentState effectiveState,
    Optional<ConsentStatusReason> reason,
    TelemetryPolicy policy) {
  /**
   * Creates an immutable value. Non-null and immutable-value rules apply. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param storedState Stored native consent state.
   * @param effectiveState Effective state after native record/version checks.
   * @param reason Absent when no ineffective-state reason is reported.
   * @param policy Administrative policy captured in the same native status response.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public ConsentStatus(
      ConsentState storedState,
      ConsentState effectiveState,
      Optional<ConsentStatusReason> reason,
      TelemetryPolicy policy) {
    Objects.requireNonNull(storedState, "storedState");
    Objects.requireNonNull(effectiveState, "effectiveState");
    Objects.requireNonNull(reason, "reason");
    Objects.requireNonNull(policy, "policy");

    this.storedState = storedState;
    this.effectiveState = effectiveState;
    this.reason = reason;
    this.policy = policy;
  }

  /**
   * Stored native consent state. Returns the immutable component without native access. Values own
   * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public ConsentState storedState() {
    return storedState;
  }

  /**
   * Effective state after native record/version checks. Returns the immutable component without
   * native access. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public ConsentState effectiveState() {
    return effectiveState;
  }

  /**
   * Absent when no ineffective-state reason is reported. Returns the immutable component without
   * native access. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<ConsentStatusReason> reason() {
    return reason;
  }

  /**
   * Administrative policy captured in the same native status response. Returns the immutable
   * component without native access. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public TelemetryPolicy policy() {
    return policy;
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
    return other instanceof ConsentStatus that
        && Objects.equals(this.storedState, that.storedState)
        && Objects.equals(this.effectiveState, that.effectiveState)
        && Objects.equals(this.reason, that.reason)
        && Objects.equals(this.policy, that.policy);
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
    return Objects.hash(storedState, effectiveState, reason, policy);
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
    return "ConsentStatus[redacted]";
  }
}
