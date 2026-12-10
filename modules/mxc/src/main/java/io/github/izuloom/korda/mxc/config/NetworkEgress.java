package io.github.izuloom.korda.mxc.config;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Typed directional egress policy; native precedence and backend limits are retained. Validation:
 * Non-null Optional wrappers and immutable-value rules apply; native semantic validation remains
 * authoritative. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
 * Collections preserve order, reject null members and are unmodifiable. No native resource is
 * retained. Immutable values may be freely shared across threads.
 *
 * @param defaultAction Exact egress.default choice or omission. Returns the immutable component
 *     without native access.
 * @param allow Ordered allow rules; an explicit empty list is preserved. Returns the immutable
 *     component without native access.
 * @param deny Ordered deny rules; an explicit empty list is preserved. Returns the immutable
 *     component without native access.
 */
public record NetworkEgress(
    Optional<NetworkAction> defaultAction,
    Optional<List<NetworkRule>> allow,
    Optional<List<NetworkRule>> deny) {
  /**
   * Creates an immutable value. Non-null Optional wrappers and immutable-value rules apply; native
   * semantic validation remains authoritative. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @param defaultAction Exact egress.default choice or omission.
   * @param allow Ordered allow rules; an explicit empty list is preserved.
   * @param deny Ordered deny rules; an explicit empty list is preserved.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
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
   * Exact egress.default choice or omission. Returns the immutable component without native access.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<NetworkAction> defaultAction() {
    return defaultAction;
  }

  /**
   * Ordered allow rules; an explicit empty list is preserved. Returns the immutable component
   * without native access. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<List<NetworkRule>> allow() {
    return allow;
  }

  /**
   * Ordered deny rules; an explicit empty list is preserved. Returns the immutable component
   * without native access. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<List<NetworkRule>> deny() {
    return deny;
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
    return other instanceof NetworkEgress that
        && Objects.equals(this.defaultAction, that.defaultAction)
        && Objects.equals(this.allow, that.allow)
        && Objects.equals(this.deny, that.deny);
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
    return Objects.hash(defaultAction, allow, deny);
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
    return "NetworkEgress[redacted]";
  }
}
