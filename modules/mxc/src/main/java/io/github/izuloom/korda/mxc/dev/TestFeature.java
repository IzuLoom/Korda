package io.github.izuloom.korda.mxc.dev;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Complete typed Linux-common Dev TestFeature; it is not a new sandbox mechanism. Instances are
 * immutable.
 *
 * @param message Optional development placeholder message, preserving empty versus omitted.
 */
public record TestFeature(Optional<String> message) {
  /**
   * Creates the optional Dev placeholder while preserving an omitted or empty message.
   *
   * @param message Optional development placeholder message, preserving empty versus omitted.
   * @throws NullPointerException if {@code message} is {@code null}
   * @throws IllegalArgumentException if the message contains NUL, is malformed Unicode or exceeds
   *     the UTF-8 budget
   */
  public TestFeature(Optional<String> message) {
    Objects.requireNonNull(message, "message");
    message.ifPresent(x -> Values.text(x, false, false));
    this.message = message;
  }

  /**
   * {@return optional development placeholder message, preserving empty versus omitted}
   */
  public Optional<String> message() {
    return message;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof TestFeature that && Objects.equals(this.message, that.message);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(message);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "TestFeature[redacted]";
  }
}
