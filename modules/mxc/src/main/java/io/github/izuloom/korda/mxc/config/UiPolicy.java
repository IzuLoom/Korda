package io.github.izuloom.korda.mxc.config;

import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Complete common UI Schema shape. The pinned Bubblewrap/LXC source accepts and ignores a present
 * ui object; Java deliberately fails invocation with POLICY_VALIDATION before native entry for any
 * present object, including empty/default values. Non-null Optional wrappers and immutable-value
 * rules apply; native semantic validation remains authoritative.
 *
 * @param disable Optional UI disable intent; upstream Linux does not enforce this field.
 * @param clipboard Optional clipboard intent; upstream Linux does not enforce this field.
 * @param injection Optional input injection intent; upstream Linux does not enforce this field.
 */
public record UiPolicy(
    Optional<Boolean> disable, Optional<ClipboardPolicy> clipboard, Optional<Boolean> injection) {
  /**
   * Non-null Optional wrappers and immutable-value rules apply; native semantic validation remains
   * authoritative.
   *
   * @param disable Optional UI disable intent; upstream Linux does not enforce this field.
   * @param clipboard Optional clipboard intent; upstream Linux does not enforce this field.
   * @param injection Optional input injection intent; upstream Linux does not enforce this field.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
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
   * Optional UI disable intent; upstream Linux does not enforce this field.
   *
   * @return optional UI disable intent
   */
  public Optional<Boolean> disable() {
    return disable;
  }

  /**
   * Optional clipboard intent; upstream Linux does not enforce this field.
   *
   * @return optional clipboard intent
   */
  public Optional<ClipboardPolicy> clipboard() {
    return clipboard;
  }

  /**
   * Optional input injection intent; upstream Linux does not enforce this field.
   *
   * @return optional input injection intent
   */
  public Optional<Boolean> injection() {
    return injection;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof UiPolicy that
        && Objects.equals(this.disable, that.disable)
        && Objects.equals(this.clipboard, that.clipboard)
        && Objects.equals(this.injection, that.injection);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(disable, clipboard, injection);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "UiPolicy[redacted]";
  }

  /**
   * Returns a value whose optional fields are all omitted; it does not rewrite omission to
   * permissive values.
   *
   * @return a value with every optional field omitted
   */
  public static UiPolicy defaults() {
    return new UiPolicy(Optional.empty(), Optional.empty(), Optional.empty());
  }
}
