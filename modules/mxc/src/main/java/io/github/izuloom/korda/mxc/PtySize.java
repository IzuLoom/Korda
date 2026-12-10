package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Native terminal dimensions, named in columns/rows order; the ABI carrier is u16 but the native
 * semantic ceiling is 32767. Validation: Both dimensions must be 1..32767; reject invalid values
 * before any native resize. Values own defensive immutable copies; byte-array inputs and outputs
 * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
 * resource is retained. Immutable values may be freely shared across threads.
 *
 * @param columns Terminal columns, inclusive range 1..32767. Returns the immutable component
 *     without native access.
 * @param rows Terminal rows, inclusive range 1..32767. Returns the immutable component without
 *     native access.
 */
public record PtySize(int columns, int rows) {
  /**
   * Creates an immutable value. Both dimensions must be 1..32767; reject invalid values before any
   * native resize. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @param columns Terminal columns, inclusive range 1..32767.
   * @param rows Terminal rows, inclusive range 1..32767.
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public PtySize(int columns, int rows) {
    Values.range(columns, 1, 32767, "columns");
    Values.range(rows, 1, 32767, "rows");
    this.columns = columns;
    this.rows = rows;
  }

  /**
   * Terminal columns, inclusive range 1..32767. Returns the immutable component without native
   * access. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public int columns() {
    return columns;
  }

  /**
   * Terminal rows, inclusive range 1..32767. Returns the immutable component without native access.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public int rows() {
    return rows;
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
    return other instanceof PtySize that && this.columns == that.columns && this.rows == that.rows;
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
    return Objects.hash(columns, rows);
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
    return "PtySize[redacted]";
  }

  /**
   * Returns 80 columns by 24 rows. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public static PtySize defaults() {
    return new PtySize(80, 24);
  }
}
