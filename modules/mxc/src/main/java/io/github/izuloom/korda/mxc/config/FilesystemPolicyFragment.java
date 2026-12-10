package io.github.izuloom.korda.mxc.config;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A composable discovery result which grants no access by itself. Validation: Non-null and
 * immutable-value rules apply. Values own defensive immutable copies; byte-array inputs and outputs
 * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
 * resource is retained. Immutable values may be freely shared across threads.
 *
 * @param readonlyPaths Ordered discovered read-only paths. Returns the immutable component without
 *     native access.
 * @param readwritePaths Ordered discovered read-write paths. Returns the immutable component
 *     without native access.
 */
public record FilesystemPolicyFragment(List<Path> readonlyPaths, List<Path> readwritePaths) {
  /**
   * Creates an immutable value. Non-null and immutable-value rules apply. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param readonlyPaths Ordered discovered read-only paths.
   * @param readwritePaths Ordered discovered read-write paths.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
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
   * Ordered discovered read-only paths. Returns the immutable component without native access.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public List<Path> readonlyPaths() {
    return readonlyPaths;
  }

  /**
   * Ordered discovered read-write paths. Returns the immutable component without native access.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public List<Path> readwritePaths() {
    return readwritePaths;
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
    return other instanceof FilesystemPolicyFragment that
        && Objects.equals(this.readonlyPaths, that.readonlyPaths)
        && Objects.equals(this.readwritePaths, that.readwritePaths);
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
    return Objects.hash(readonlyPaths, readwritePaths);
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
    return "FilesystemPolicyFragment[redacted]";
  }
}
