package io.github.izuloom.korda.mxc.config;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A composable discovery result which grants no access by itself. Instances are immutable.
 *
 * @param readonlyPaths Ordered discovered read-only paths.
 * @param readwritePaths Ordered discovered read-write paths.
 */
public record FilesystemPolicyFragment(List<Path> readonlyPaths, List<Path> readwritePaths) {
  /**
   * Snapshots the read-only and read-write paths.
   *
   * @param readonlyPaths Ordered discovered read-only paths.
   * @param readwritePaths Ordered discovered read-write paths.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws IllegalArgumentException if any path contains invalid or oversized text
   */
  public FilesystemPolicyFragment(List<Path> readonlyPaths, List<Path> readwritePaths) {
    readonlyPaths = List.copyOf(readonlyPaths);
    readwritePaths = List.copyOf(readwritePaths);
    readonlyPaths.forEach(Values::path);
    readwritePaths.forEach(Values::path);
    this.readonlyPaths = readonlyPaths;
    this.readwritePaths = readwritePaths;
  }

  /**
   * {@return ordered discovered read-only paths}
   */
  public List<Path> readonlyPaths() {
    return readonlyPaths;
  }

  /**
   * {@return ordered discovered read-write paths}
   */
  public List<Path> readwritePaths() {
    return readwritePaths;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof FilesystemPolicyFragment that
        && Objects.equals(this.readonlyPaths, that.readonlyPaths)
        && Objects.equals(this.readwritePaths, that.readwritePaths);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(readonlyPaths, readwritePaths);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "FilesystemPolicyFragment[redacted]";
  }
}
