package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Detached canonical consent message. It is output data, never UI authored by the SDK. Validation:
 * Non-null and immutable-value rules apply. Values own defensive immutable copies; byte-array
 * inputs and outputs are cloned. Collections preserve order, reject null members and are
 * unmodifiable. No native resource is retained. Immutable values may be freely shared across
 * threads.
 *
 * @param id Canonical independently localizable message identifier. Returns the immutable component
 *     without native access.
 * @param text Canonical localized message text. Returns the immutable component without native
 *     access.
 */
public record ConsentMessage(String id, String text) {
  /**
   * Creates an immutable value. Non-null and immutable-value rules apply. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param id Canonical independently localizable message identifier.
   * @param text Canonical localized message text.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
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
   * Canonical independently localizable message identifier. Returns the immutable component without
   * native access. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String id() {
    return id;
  }

  /**
   * Canonical localized message text. Returns the immutable component without native access. Values
   * own defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String text() {
    return text;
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
    return other instanceof ConsentMessage that
        && Objects.equals(this.id, that.id)
        && Objects.equals(this.text, that.text);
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
    return Objects.hash(id, text);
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
    return "ConsentMessage[redacted]";
  }
}
