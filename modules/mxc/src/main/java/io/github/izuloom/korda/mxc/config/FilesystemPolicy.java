package io.github.izuloom.korda.mxc.config;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Complete common filesystem policy; Java preserves input path spelling and does not resolve
 * symlinks or expand access. Validation: Non-null and immutable-value rules apply. Values own
 * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve order,
 * reject null members and are unmodifiable. No native resource is retained. Immutable values may be
 * freely shared across threads.
 *
 * @param readonlyPaths Optional ordered read-only paths. Returns the immutable component without
 *     native access.
 * @param readwritePaths Optional ordered read-write paths. Returns the immutable component without
 *     native access.
 * @param deniedPaths Optional ordered denied paths. Returns the immutable component without native
 *     access.
 */
public record FilesystemPolicy(
    Optional<List<Path>> readonlyPaths,
    Optional<List<Path>> readwritePaths,
    Optional<List<Path>> deniedPaths) {
  /**
   * Creates an immutable value. Non-null and immutable-value rules apply. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param readonlyPaths Optional ordered read-only paths.
   * @param readwritePaths Optional ordered read-write paths.
   * @param deniedPaths Optional ordered denied paths.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public FilesystemPolicy(
      Optional<List<Path>> readonlyPaths,
      Optional<List<Path>> readwritePaths,
      Optional<List<Path>> deniedPaths) {
    readonlyPaths = Objects.requireNonNull(readonlyPaths, "readonlyPaths").map(List::copyOf);
    readwritePaths = Objects.requireNonNull(readwritePaths, "readwritePaths").map(List::copyOf);
    deniedPaths = Objects.requireNonNull(deniedPaths, "deniedPaths").map(List::copyOf);
    readonlyPaths.ifPresent(xs -> xs.forEach(Values::path));
    readwritePaths.ifPresent(xs -> xs.forEach(Values::path));
    deniedPaths.ifPresent(xs -> xs.forEach(Values::path));
    this.readonlyPaths = readonlyPaths;
    this.readwritePaths = readwritePaths;
    this.deniedPaths = deniedPaths;
  }

  /**
   * Optional ordered read-only paths. Returns the immutable component without native access. Values
   * own defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<List<Path>> readonlyPaths() {
    return readonlyPaths;
  }

  /**
   * Optional ordered read-write paths. Returns the immutable component without native access.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<List<Path>> readwritePaths() {
    return readwritePaths;
  }

  /**
   * Optional ordered denied paths. Returns the immutable component without native access. Values
   * own defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<List<Path>> deniedPaths() {
    return deniedPaths;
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
    return other instanceof FilesystemPolicy that
        && Objects.equals(this.readonlyPaths, that.readonlyPaths)
        && Objects.equals(this.readwritePaths, that.readwritePaths)
        && Objects.equals(this.deniedPaths, that.deniedPaths);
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
    return Objects.hash(readonlyPaths, readwritePaths, deniedPaths);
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
    return "FilesystemPolicy[redacted]";
  }

  /**
   * Returns all three path lists omitted. Values own defensive immutable copies; byte-array inputs
   * and outputs are cloned. Collections preserve order, reject null members and are unmodifiable.
   * No native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public static FilesystemPolicy defaults() {
    return new FilesystemPolicy(Optional.empty(), Optional.empty(), Optional.empty());
  }

  /**
   * Creates a new builder with all path lists omitted. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public static FilesystemPolicy.Builder builder() {
    return new Builder();
  }

  /**
   * Mutable filesystem authoring builder; build snapshots all lists. Validation: Non-null and
   * immutable-value rules apply. A builder owns mutable authoring state; build returns an
   * independent immutable snapshot. Reusing a builder never mutates an earlier value. Builder
   * instances are not thread-safe and must be confined or externally synchronized.
   */
  public static final class Builder {
    /**
     * Sets readonlyPaths without normalization, canonicalization or implicit union. A builder owns
     * mutable authoring state; build returns an independent immutable snapshot. Reusing a builder
     * never mutates an earlier value. Builder instances are not thread-safe and must be confined or
     * externally synchronized.
     *
     * @param paths Ordered paths; an explicit empty list is retained.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public FilesystemPolicy.Builder readonlyPaths(List<Path> paths) {
      this.readonlyPaths = Optional.of(List.copyOf(paths));
      return this;
    }

    /**
     * Resets readonlyPaths to omission. A builder owns mutable authoring state; build returns an
     * independent immutable snapshot. Reusing a builder never mutates an earlier value. Builder
     * instances are not thread-safe and must be confined or externally synchronized.
     *
     * @return the observed result described above
     */
    public FilesystemPolicy.Builder omitReadonlyPaths() {
      this.readonlyPaths = Optional.empty();
      return this;
    }

    /**
     * Sets readwritePaths without normalization, canonicalization or implicit union. A builder owns
     * mutable authoring state; build returns an independent immutable snapshot. Reusing a builder
     * never mutates an earlier value. Builder instances are not thread-safe and must be confined or
     * externally synchronized.
     *
     * @param paths Ordered paths; an explicit empty list is retained.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public FilesystemPolicy.Builder readwritePaths(List<Path> paths) {
      this.readwritePaths = Optional.of(List.copyOf(paths));
      return this;
    }

    /**
     * Resets readwritePaths to omission. A builder owns mutable authoring state; build returns an
     * independent immutable snapshot. Reusing a builder never mutates an earlier value. Builder
     * instances are not thread-safe and must be confined or externally synchronized.
     *
     * @return the observed result described above
     */
    public FilesystemPolicy.Builder omitReadwritePaths() {
      this.readwritePaths = Optional.empty();
      return this;
    }

    /**
     * Sets deniedPaths without normalization, canonicalization or implicit union. A builder owns
     * mutable authoring state; build returns an independent immutable snapshot. Reusing a builder
     * never mutates an earlier value. Builder instances are not thread-safe and must be confined or
     * externally synchronized.
     *
     * @param paths Ordered paths; an explicit empty list is retained.
     * @return the observed result described above
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public FilesystemPolicy.Builder deniedPaths(List<Path> paths) {
      this.deniedPaths = Optional.of(List.copyOf(paths));
      return this;
    }

    /**
     * Resets deniedPaths to omission. A builder owns mutable authoring state; build returns an
     * independent immutable snapshot. Reusing a builder never mutates an earlier value. Builder
     * instances are not thread-safe and must be confined or externally synchronized.
     *
     * @return the observed result described above
     */
    public FilesystemPolicy.Builder omitDeniedPaths() {
      this.deniedPaths = Optional.empty();
      return this;
    }

    /**
     * Returns an immutable independent filesystem value; subsequent builder edits have no effect. A
     * builder owns mutable authoring state; build returns an independent immutable snapshot.
     * Reusing a builder never mutates an earlier value. Builder instances are not thread-safe and
     * must be confined or externally synchronized.
     *
     * @return the observed result described above
     */
    public FilesystemPolicy build() {
      return new FilesystemPolicy(readonlyPaths, readwritePaths, deniedPaths);
    }

    private Builder() {}

    private Optional<List<Path>> readonlyPaths = Optional.empty();
    private Optional<List<Path>> readwritePaths = Optional.empty();
    private Optional<List<Path>> deniedPaths = Optional.empty();
  }
}
