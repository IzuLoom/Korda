package io.github.izuloom.korda.mxc;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Complete request/withdraw action result; NOT_APPLICABLE is a successful Linux result. Instances
 * are immutable.
 *
 * @param result Exact action outcome.
 * @param status Complete resulting stored/effective states, reason and co-observed policy.
 */
public record ConsentActionOutcome(ConsentActionResult result, ConsentStatus status) {
  /**
   * Pairs the outcome of a consent action with the status it returned.
   *
   * @param result Exact action outcome.
   * @param status Complete resulting stored/effective states, reason and co-observed policy.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   */
  public ConsentActionOutcome(ConsentActionResult result, ConsentStatus status) {
    Objects.requireNonNull(result, "result");
    Objects.requireNonNull(status, "status");

    this.result = result;
    this.status = status;
  }

  /**
   * {@return exact action outcome}
   */
  public ConsentActionResult result() {
    return result;
  }

  /**
   * {@return complete resulting stored/effective states, reason and co-observed policy}
   */
  public ConsentStatus status() {
    return status;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof ConsentActionOutcome that
        && Objects.equals(this.result, that.result)
        && Objects.equals(this.status, that.status);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(result, status);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "ConsentActionOutcome[redacted]";
  }

  /**
   * {@return status().policy() from the same native action response without a second query}
   */
  public TelemetryPolicy policy() {
    return status.policy();
  }
}
