package io.github.izuloom.korda.mxc.config;

import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * One-shot teardown choices; they do not enable generic lifecycle phases on Bubblewrap or LXC.
 * Validation: Non-null Optional wrappers and immutable-value rules apply; native semantic
 * validation remains authoritative. Values own defensive immutable copies; byte-array inputs and
 * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
 * native resource is retained. Immutable values may be freely shared across threads.
 *
 * @param destroyOnExit Optional one-shot destroyOnExit value. Returns the immutable component
 *     without native access.
 * @param preservePolicy Optional one-shot preservePolicy value. Returns the immutable component
 *     without native access.
 */
public record LifecyclePolicy(Optional<Boolean> destroyOnExit, Optional<Boolean> preservePolicy) {
  /**
   * Creates an immutable value. Non-null Optional wrappers and immutable-value rules apply; native
   * semantic validation remains authoritative. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @param destroyOnExit Optional one-shot destroyOnExit value.
   * @param preservePolicy Optional one-shot preservePolicy value.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public LifecyclePolicy(Optional<Boolean> destroyOnExit, Optional<Boolean> preservePolicy) {
    Objects.requireNonNull(destroyOnExit, "destroyOnExit");
    Objects.requireNonNull(preservePolicy, "preservePolicy");

    this.destroyOnExit = destroyOnExit;
    this.preservePolicy = preservePolicy;
  }

  /**
   * Optional one-shot destroyOnExit value. Returns the immutable component without native access.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<Boolean> destroyOnExit() {
    return destroyOnExit;
  }

  /**
   * Optional one-shot preservePolicy value. Returns the immutable component without native access.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<Boolean> preservePolicy() {
    return preservePolicy;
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
    return other instanceof LifecyclePolicy that
        && Objects.equals(this.destroyOnExit, that.destroyOnExit)
        && Objects.equals(this.preservePolicy, that.preservePolicy);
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
    return Objects.hash(destroyOnExit, preservePolicy);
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
    return "LifecyclePolicy[redacted]";
  }

  /**
   * Returns a value whose optional fields are all omitted; it does not rewrite omission to
   * permissive values. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public static LifecyclePolicy defaults() {
    return new LifecyclePolicy(Optional.empty(), Optional.empty());
  }
}
