package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Native terminal dimensions, named in columns/rows order; the ABI carrier is u16 but the native
 * semantic ceiling is 32767. Both dimensions must be 1..32767; reject invalid values before any
 * native resize. Instances are immutable.
 *
 * @param columns Terminal columns, inclusive range 1..32767.
 * @param rows Terminal rows, inclusive range 1..32767.
 */
public record PtySize(int columns, int rows) {
  /**
   * Both dimensions must be 1..32767; reject invalid values before any native resize.
   *
   * @param columns Terminal columns, inclusive range 1..32767.
   * @param rows Terminal rows, inclusive range 1..32767.
   * @throws IllegalArgumentException if the column or row count is outside 1 to 32767
   */
  public PtySize(int columns, int rows) {
    Values.range(columns, 1, 32767, "columns");
    Values.range(rows, 1, 32767, "rows");
    this.columns = columns;
    this.rows = rows;
  }

  /**
   * {@return terminal columns, inclusive range 1..32767}
   */
  public int columns() {
    return columns;
  }

  /**
   * {@return terminal rows, inclusive range 1..32767}
   */
  public int rows() {
    return rows;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof PtySize that && this.columns == that.columns && this.rows == that.rows;
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(columns, rows);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "PtySize[redacted]";
  }

  /**
   * Returns 80 columns by 24 rows.
   *
   * @return the default terminal size of 80 columns and 24 rows
   */
  public static PtySize defaults() {
    return new PtySize(80, 24);
  }
}
