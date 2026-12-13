package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Strongly typed exact native isolation-tier name; retaining legacy values does not promise a Linux
 * tier ladder. Nonempty well-formed Unicode without NUL; retain unknown names without coercion.
 * Instances are immutable.
 *
 * @param wireName Nonempty exact case-sensitive wire identifier.
 */
public record IsolationTier(String wireName) {
  /**
   * Nonempty well-formed Unicode without NUL; retain unknown names without coercion.
   *
   * @param wireName Nonempty exact case-sensitive wire identifier.
   * @throws NullPointerException if {@code wireName} is {@code null}
   * @throws IllegalArgumentException if the wire name is empty, contains NUL, is malformed Unicode
   *     or exceeds the UTF-8 budget
   */
  public IsolationTier(String wireName) {
    Objects.requireNonNull(wireName, "wireName");
    Values.text(wireName, false, true);
    this.wireName = wireName;
  }

  /**
   * Nonempty exact case-sensitive wire identifier.
   *
   * @return the exact case-sensitive wire identifier
   */
  public String wireName() {
    return wireName;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof IsolationTier that && Objects.equals(this.wireName, that.wireName);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(wireName);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "IsolationTier[redacted]";
  }

  /**
   * Known wire identifier base-container.
   */
  public static final IsolationTier BASE_CONTAINER = new IsolationTier("base-container");

  /**
   * Known wire identifier appcontainer-bfs.
   */
  public static final IsolationTier APPCONTAINER_BFS = new IsolationTier("appcontainer-bfs");

  /**
   * Known wire identifier appcontainer-dacl.
   */
  public static final IsolationTier APPCONTAINER_DACL = new IsolationTier("appcontainer-dacl");
}
