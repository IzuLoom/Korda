package io.github.izuloom.korda.mxc;

import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Complete C ABI status response: separate stored/effective consent states, optional reason and
 * co-observed policy. Instances are immutable.
 *
 * @param storedState Stored native consent state.
 * @param effectiveState Effective state after native record/version checks.
 * @param reason Absent when no ineffective-state reason is reported.
 * @param policy Administrative policy captured in the same native status response.
 */
public record ConsentStatus(
    ConsentState storedState,
    ConsentState effectiveState,
    Optional<ConsentStatusReason> reason,
    TelemetryPolicy policy) {
  /**
   * Records the stored and effective consent states and their associated policy.
   *
   * @param storedState Stored native consent state.
   * @param effectiveState Effective state after native record/version checks.
   * @param reason Absent when no ineffective-state reason is reported.
   * @param policy Administrative policy captured in the same native status response.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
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
   * {@return stored native consent state}
   */
  public ConsentState storedState() {
    return storedState;
  }

  /**
   * {@return effective state after native record/version checks}
   */
  public ConsentState effectiveState() {
    return effectiveState;
  }

  /**
   * Absent when no ineffective-state reason is reported.
   *
   * @return the reported reason for ineffective consent, if present
   */
  public Optional<ConsentStatusReason> reason() {
    return reason;
  }

  /**
   * {@return administrative policy captured in the same native status response}
   */
  public TelemetryPolicy policy() {
    return policy;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof ConsentStatus that
        && Objects.equals(this.storedState, that.storedState)
        && Objects.equals(this.effectiveState, that.effectiveState)
        && Objects.equals(this.reason, that.reason)
        && Objects.equals(this.policy, that.policy);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(storedState, effectiveState, reason, policy);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "ConsentStatus[redacted]";
  }
}
