package io.github.izuloom.korda.mxc.config;

import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * One-shot teardown choices; they do not enable generic lifecycle phases on Bubblewrap or LXC.
 * Non-null Optional wrappers and immutable-value rules apply; native semantic validation remains
 * authoritative.
 *
 * @param destroyOnExit Optional one-shot destroyOnExit value.
 * @param preservePolicy Optional one-shot preservePolicy value.
 */
public record LifecyclePolicy(Optional<Boolean> destroyOnExit, Optional<Boolean> preservePolicy) {
  /**
   * Non-null Optional wrappers and immutable-value rules apply; native semantic validation remains
   * authoritative.
   *
   * @param destroyOnExit Optional one-shot destroyOnExit value.
   * @param preservePolicy Optional one-shot preservePolicy value.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   */
  public LifecyclePolicy(Optional<Boolean> destroyOnExit, Optional<Boolean> preservePolicy) {
    Objects.requireNonNull(destroyOnExit, "destroyOnExit");
    Objects.requireNonNull(preservePolicy, "preservePolicy");

    this.destroyOnExit = destroyOnExit;
    this.preservePolicy = preservePolicy;
  }

  /**
   * {@return optional one-shot destroyOnExit value}
   */
  public Optional<Boolean> destroyOnExit() {
    return destroyOnExit;
  }

  /**
   * {@return optional one-shot preservePolicy value}
   */
  public Optional<Boolean> preservePolicy() {
    return preservePolicy;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof LifecyclePolicy that
        && Objects.equals(this.destroyOnExit, that.destroyOnExit)
        && Objects.equals(this.preservePolicy, that.preservePolicy);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(destroyOnExit, preservePolicy);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "LifecyclePolicy[redacted]";
  }

  /**
   * Returns a value whose optional fields are all omitted; it does not rewrite omission to
   * permissive values.
   *
   * @return a value with every optional field omitted
   */
  public static LifecyclePolicy defaults() {
    return new LifecyclePolicy(Optional.empty(), Optional.empty());
  }
}
