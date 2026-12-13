package io.github.izuloom.korda.mxc;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Spawn-only IO configuration. Instances are immutable.
 *
 * @param stdio PIPE by default, or explicit INHERIT.
 */
public record SpawnOptions(StdioMode stdio) {
  /**
   * Selects how the child process receives its standard streams.
   *
   * @param stdio PIPE by default, or explicit INHERIT.
   * @throws NullPointerException if {@code stdio} is {@code null}
   */
  public SpawnOptions(StdioMode stdio) {
    Objects.requireNonNull(stdio, "stdio");

    this.stdio = stdio;
  }

  /**
   * {@return PIPE by default, or explicit INHERIT}
   */
  public StdioMode stdio() {
    return stdio;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof SpawnOptions that && Objects.equals(this.stdio, that.stdio);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(stdio);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "SpawnOptions[redacted]";
  }

  /**
   * Returns PIPE stdio.
   *
   * @return options with piped standard streams
   */
  public static SpawnOptions defaults() {
    return new SpawnOptions(StdioMode.PIPE);
  }

  /**
   * Returns explicit INHERIT stdio; this does not bypass backend validation.
   *
   * @return options with inherited standard streams
   */
  public static SpawnOptions inherited() {
    return new SpawnOptions(StdioMode.INHERIT);
  }
}
