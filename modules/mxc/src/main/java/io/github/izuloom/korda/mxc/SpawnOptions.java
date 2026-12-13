package io.github.izuloom.korda.mxc;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Spawn-only IO configuration. Validation: Non-null and immutable-value rules apply. Values own
 * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve order,
 * reject null members and are unmodifiable. No native resource is retained. Immutable values may be
 * freely shared across threads.
 *
 * @param stdio PIPE by default, or explicit INHERIT. Returns the immutable component without native
 *     access.
 */
public record SpawnOptions(StdioMode stdio) {
  /**
   * Creates an immutable value. Non-null and immutable-value rules apply. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param stdio PIPE by default, or explicit INHERIT.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public SpawnOptions(StdioMode stdio) {
    Objects.requireNonNull(stdio, "stdio");

    this.stdio = stdio;
  }

  /**
   * PIPE by default, or explicit INHERIT. Returns the immutable component without native access.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public StdioMode stdio() {
    return stdio;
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
    return other instanceof SpawnOptions that && Objects.equals(this.stdio, that.stdio);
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
    return Objects.hash(stdio);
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
    return "SpawnOptions[redacted]";
  }

  /**
   * Returns PIPE stdio. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public static SpawnOptions defaults() {
    return new SpawnOptions(StdioMode.PIPE);
  }

  /**
   * Returns explicit INHERIT stdio; this does not bypass backend validation. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @return the observed result described above
   */
  public static SpawnOptions inherited() {
    return new SpawnOptions(StdioMode.INHERIT);
  }
}
