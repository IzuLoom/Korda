package io.github.izuloom.korda.mxc.config;

import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Complete common UI Schema shape. The pinned Bubblewrap/LXC source accepts and ignores a present
 * ui object; Java deliberately fails invocation with POLICY_VALIDATION before native entry for any
 * present object, including empty/default values. Validation: Non-null Optional wrappers and
 * immutable-value rules apply; native semantic validation remains authoritative. Values own
 * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve order,
 * reject null members and are unmodifiable. No native resource is retained. Immutable values may be
 * freely shared across threads.
 *
 * @param disable Optional UI disable intent; upstream Linux does not enforce this field. Returns
 *     the immutable component without native access.
 * @param clipboard Optional clipboard intent; upstream Linux does not enforce this field. Returns
 *     the immutable component without native access.
 * @param injection Optional input injection intent; upstream Linux does not enforce this field.
 *     Returns the immutable component without native access.
 */
public record UiPolicy(
    Optional<Boolean> disable, Optional<ClipboardPolicy> clipboard, Optional<Boolean> injection) {
  /**
   * Creates an immutable value. Non-null Optional wrappers and immutable-value rules apply; native
   * semantic validation remains authoritative. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @param disable Optional UI disable intent; upstream Linux does not enforce this field.
   * @param clipboard Optional clipboard intent; upstream Linux does not enforce this field.
   * @param injection Optional input injection intent; upstream Linux does not enforce this field.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public UiPolicy(
      Optional<Boolean> disable, Optional<ClipboardPolicy> clipboard, Optional<Boolean> injection) {
    Objects.requireNonNull(disable, "disable");
    Objects.requireNonNull(clipboard, "clipboard");
    Objects.requireNonNull(injection, "injection");

    this.disable = disable;
    this.clipboard = clipboard;
    this.injection = injection;
  }

  /**
   * Optional UI disable intent; upstream Linux does not enforce this field. Returns the immutable
   * component without native access. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<Boolean> disable() {
    return disable;
  }

  /**
   * Optional clipboard intent; upstream Linux does not enforce this field. Returns the immutable
   * component without native access. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<ClipboardPolicy> clipboard() {
    return clipboard;
  }

  /**
   * Optional input injection intent; upstream Linux does not enforce this field. Returns the
   * immutable component without native access. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public Optional<Boolean> injection() {
    return injection;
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
    return other instanceof UiPolicy that
        && Objects.equals(this.disable, that.disable)
        && Objects.equals(this.clipboard, that.clipboard)
        && Objects.equals(this.injection, that.injection);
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
    return Objects.hash(disable, clipboard, injection);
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
    return "UiPolicy[redacted]";
  }

  /**
   * Returns a value whose optional fields are all omitted; it does not rewrite omission to
   * permissive values. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public static UiPolicy defaults() {
    return new UiPolicy(Optional.empty(), Optional.empty(), Optional.empty());
  }
}
