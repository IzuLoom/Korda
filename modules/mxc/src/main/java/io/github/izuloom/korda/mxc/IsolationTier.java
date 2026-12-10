package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Strongly typed exact native isolation-tier name; retaining legacy values does not promise a Linux
 * tier ladder. Validation: Nonempty well-formed Unicode without NUL; retain unknown names without
 * coercion. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
 * Collections preserve order, reject null members and are unmodifiable. No native resource is
 * retained. Immutable values may be freely shared across threads.
 *
 * @param wireName Nonempty exact case-sensitive wire identifier. Returns the immutable component
 *     without native access.
 */
public record IsolationTier(String wireName) {
  /**
   * Creates an immutable value. Nonempty well-formed Unicode without NUL; retain unknown names
   * without coercion. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @param wireName Nonempty exact case-sensitive wire identifier.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public IsolationTier(String wireName) {
    Objects.requireNonNull(wireName, "wireName");
    Values.text(wireName, false, true);
    this.wireName = wireName;
  }

  /**
   * Nonempty exact case-sensitive wire identifier. Returns the immutable component without native
   * access. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String wireName() {
    return wireName;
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
    return other instanceof IsolationTier that && Objects.equals(this.wireName, that.wireName);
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
    return Objects.hash(wireName);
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
    return "IsolationTier[redacted]";
  }

  /**
   * Known wire identifier base-container. Values own defensive immutable copies; byte-array inputs
   * and outputs are cloned. Collections preserve order, reject null members and are unmodifiable.
   * No native resource is retained. Immutable values may be freely shared across threads.
   */
  public static final IsolationTier BASE_CONTAINER = new IsolationTier("base-container");

  /**
   * Known wire identifier appcontainer-bfs. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   */
  public static final IsolationTier APPCONTAINER_BFS = new IsolationTier("appcontainer-bfs");

  /**
   * Known wire identifier appcontainer-dacl. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   */
  public static final IsolationTier APPCONTAINER_DACL = new IsolationTier("appcontainer-dacl");
}
