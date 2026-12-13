package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Detached canonical consent message. It is output data, never UI authored by the SDK. Instances
 * are immutable.
 *
 * @param id Canonical independently localizable message identifier.
 * @param text Canonical localized message text.
 */
public record ConsentMessage(String id, String text) {
  /**
   * Creates a localized message using the supplied identifier and text.
   *
   * @param id Canonical independently localizable message identifier.
   * @param text Canonical localized message text.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws IllegalArgumentException if the identifier contains NUL or either string is malformed
   *     Unicode or exceeds the UTF-8 budget
   */
  public ConsentMessage(String id, String text) {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(text, "text");
    Values.text(id, false, false);
    Values.text(text, true, false);
    this.id = id;
    this.text = text;
  }

  /**
   * {@return canonical independently localizable message identifier}
   */
  public String id() {
    return id;
  }

  /**
   * {@return canonical localized message text}
   */
  public String text() {
    return text;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof ConsentMessage that
        && Objects.equals(this.id, that.id)
        && Objects.equals(this.text, that.text);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(id, text);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "ConsentMessage[redacted]";
  }
}
