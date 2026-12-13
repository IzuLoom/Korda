package io.github.izuloom.korda.mxc.config;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Complete common filesystem policy; Java preserves input path spelling and does not resolve
 * symlinks or expand access. Instances are immutable.
 *
 * @param readonlyPaths Optional ordered read-only paths.
 * @param readwritePaths Optional ordered read-write paths.
 * @param deniedPaths Optional ordered denied paths.
 */
public record FilesystemPolicy(
    Optional<List<Path>> readonlyPaths,
    Optional<List<Path>> readwritePaths,
    Optional<List<Path>> deniedPaths) {
  /**
   * Snapshots the supplied path lists, preserving omitted and explicitly empty lists.
   *
   * @param readonlyPaths Optional ordered read-only paths.
   * @param readwritePaths Optional ordered read-write paths.
   * @param deniedPaths Optional ordered denied paths.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws IllegalArgumentException if any path contains invalid or oversized text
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
   * {@return optional ordered read-only paths}
   */
  public Optional<List<Path>> readonlyPaths() {
    return readonlyPaths;
  }

  /**
   * {@return optional ordered read-write paths}
   */
  public Optional<List<Path>> readwritePaths() {
    return readwritePaths;
  }

  /**
   * {@return optional ordered denied paths}
   */
  public Optional<List<Path>> deniedPaths() {
    return deniedPaths;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof FilesystemPolicy that
        && Objects.equals(this.readonlyPaths, that.readonlyPaths)
        && Objects.equals(this.readwritePaths, that.readwritePaths)
        && Objects.equals(this.deniedPaths, that.deniedPaths);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(readonlyPaths, readwritePaths, deniedPaths);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "FilesystemPolicy[redacted]";
  }

  /**
   * Returns all three path lists omitted.
   *
   * @return a filesystem policy with all path lists omitted
   */
  public static FilesystemPolicy defaults() {
    return new FilesystemPolicy(Optional.empty(), Optional.empty(), Optional.empty());
  }

  /**
   * Creates a new builder with all path lists omitted.
   *
   * @return a new builder with all path lists omitted
   */
  public static FilesystemPolicy.Builder builder() {
    return new Builder();
  }

  /**
   * Mutable filesystem authoring builder; build snapshots all lists. A builder owns mutable
   * authoring state; build returns an independent immutable snapshot. Reusing a builder never
   * mutates an earlier value. Builder instances are not thread-safe and must be confined or
   * externally synchronized.
   */
  public static final class Builder {
    /**
     * Sets readonlyPaths without normalization, canonicalization or implicit union.
     *
     * @param paths Ordered paths; an explicit empty list is retained.
     * @return this builder
     * @throws NullPointerException if {@code paths} or an entry is {@code null}
     */
    public FilesystemPolicy.Builder readonlyPaths(List<Path> paths) {
      this.readonlyPaths = Optional.of(List.copyOf(paths));
      return this;
    }

    /**
     * Resets readonlyPaths to omission.
     *
     * @return this builder
     */
    public FilesystemPolicy.Builder omitReadonlyPaths() {
      this.readonlyPaths = Optional.empty();
      return this;
    }

    /**
     * Sets readwritePaths without normalization, canonicalization or implicit union.
     *
     * @param paths Ordered paths; an explicit empty list is retained.
     * @return this builder
     * @throws NullPointerException if {@code paths} or an entry is {@code null}
     */
    public FilesystemPolicy.Builder readwritePaths(List<Path> paths) {
      this.readwritePaths = Optional.of(List.copyOf(paths));
      return this;
    }

    /**
     * Resets readwritePaths to omission.
     *
     * @return this builder
     */
    public FilesystemPolicy.Builder omitReadwritePaths() {
      this.readwritePaths = Optional.empty();
      return this;
    }

    /**
     * Sets deniedPaths without normalization, canonicalization or implicit union.
     *
     * @param paths Ordered paths; an explicit empty list is retained.
     * @return this builder
     * @throws NullPointerException if {@code paths} or an entry is {@code null}
     */
    public FilesystemPolicy.Builder deniedPaths(List<Path> paths) {
      this.deniedPaths = Optional.of(List.copyOf(paths));
      return this;
    }

    /**
     * Resets deniedPaths to omission.
     *
     * @return this builder
     */
    public FilesystemPolicy.Builder omitDeniedPaths() {
      this.deniedPaths = Optional.empty();
      return this;
    }

    /**
     * Returns an immutable independent filesystem value; subsequent builder edits have no effect.
     *
     * @return the validated immutable filesystem policy
     * @throws IllegalArgumentException if any supplied path contains invalid or oversized text
     */
    public FilesystemPolicy build() {
      return new FilesystemPolicy(readonlyPaths, readwritePaths, deniedPaths);
    }

    /**
     * Creates a builder with all path lists omitted.
     */
    private Builder() {}

    private Optional<List<Path>> readonlyPaths = Optional.empty();
    private Optional<List<Path>> readwritePaths = Optional.empty();
    private Optional<List<Path>> deniedPaths = Optional.empty();
  }
}
