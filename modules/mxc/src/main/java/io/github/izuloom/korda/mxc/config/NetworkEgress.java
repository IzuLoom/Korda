package io.github.izuloom.korda.mxc.config;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Typed directional egress policy; native precedence and backend limits are retained. Non-null
 * Optional wrappers and immutable-value rules apply; native semantic validation remains
 * authoritative.
 *
 * @param defaultAction Exact egress.default choice or omission.
 * @param allow Ordered allow rules; an explicit empty list is preserved.
 * @param deny Ordered deny rules; an explicit empty list is preserved.
 */
public record NetworkEgress(
    Optional<NetworkAction> defaultAction,
    Optional<List<NetworkRule>> allow,
    Optional<List<NetworkRule>> deny) {
  /**
   * Non-null Optional wrappers and immutable-value rules apply; native semantic validation remains
   * authoritative.
   *
   * @param defaultAction Exact egress.default choice or omission.
   * @param allow Ordered allow rules; an explicit empty list is preserved.
   * @param deny Ordered deny rules; an explicit empty list is preserved.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   */
  public NetworkEgress(
      Optional<NetworkAction> defaultAction,
      Optional<List<NetworkRule>> allow,
      Optional<List<NetworkRule>> deny) {
    Objects.requireNonNull(defaultAction, "defaultAction");
    allow = Objects.requireNonNull(allow, "allow").map(List::copyOf);
    deny = Objects.requireNonNull(deny, "deny").map(List::copyOf);

    this.defaultAction = defaultAction;
    this.allow = allow;
    this.deny = deny;
  }

  /**
   * {@return exact egress.default choice or omission}
   */
  public Optional<NetworkAction> defaultAction() {
    return defaultAction;
  }

  /**
   * Ordered allow rules; an explicit empty list is preserved.
   *
   * @return ordered allow rules
   */
  public Optional<List<NetworkRule>> allow() {
    return allow;
  }

  /**
   * Ordered deny rules; an explicit empty list is preserved.
   *
   * @return ordered deny rules
   */
  public Optional<List<NetworkRule>> deny() {
    return deny;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof NetworkEgress that
        && Objects.equals(this.defaultAction, that.defaultAction)
        && Objects.equals(this.allow, that.allow)
        && Objects.equals(this.deny, that.deny);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(defaultAction, allow, deny);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "NetworkEgress[redacted]";
  }
}
