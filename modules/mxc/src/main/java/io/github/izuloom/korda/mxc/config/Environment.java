package io.github.izuloom.korda.mxc.config;

import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Exact authoring distinction between backend defaults, replacement and ordered overlay. No
 * implicit host environment merge occurs.
 */
public sealed interface Environment
    permits Environment.BackendDefault, Environment.Replace, Environment.Overlay {
  /**
   * {@return the omission/default choice}
   */
  public static Environment.BackendDefault backendDefault() {
    return new BackendDefault();
  }

  /**
   * Returns replacement semantics; an empty list requests an empty environment.
   *
   * @param entries Ordered immutable entries; duplicates are retained and later entries win under
   *     native normalization.
   * @return a replacement environment containing a defensive copy of the entries
   * @throws NullPointerException if {@code entries} or an entry is {@code null}
   */
  public static Environment.Replace replace(List<EnvironmentEntry> entries) {
    return new Replace(entries);
  }

  /**
   * Returns explicit backend-default overlay semantics.
   *
   * @param entries Ordered immutable entries; duplicates are retained and later entries win under
   *     native normalization.
   * @return an overlay containing a defensive copy of the entries
   * @throws NullPointerException if {@code entries} or an entry is {@code null}
   */
  public static Environment.Overlay overlay(List<EnvironmentEntry> entries) {
    return new Overlay(entries);
  }

  /**
   * Omits process.env and process.inheritDefaultEnv; the pinned backend selects its own default
   * environment. Instances are immutable.
   */
  public record BackendDefault() implements Environment {
    /**
     * {@inheritDoc}
     */
    @Override
    public boolean equals(@Nullable Object other) {
      return other instanceof BackendDefault;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public int hashCode() {
      return 0;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public String toString() {
      return "BackendDefault[]";
    }
  }

  /**
   * Emits process.env, including an explicitly empty list, with inheritDefaultEnv false. Instances
   * are immutable.
   *
   * @param entries Ordered immutable entries; duplicates are retained and later entries win under
   *     native normalization.
   */
  public record Replace(List<EnvironmentEntry> entries) implements Environment {
    /**
     * Snapshots the supplied entries for complete environment replacement.
     *
     * @param entries Ordered immutable entries; duplicates are retained and later entries win under
     *     native normalization.
     * @throws NullPointerException if {@code entries} or an entry is {@code null}
     */
    public Replace(List<EnvironmentEntry> entries) {
      entries = List.copyOf(entries);

      this.entries = entries;
    }

    /**
     * Ordered immutable entries; duplicates are retained and later entries win under native
     * normalization.
     *
     * @return ordered immutable entries
     */
    public List<EnvironmentEntry> entries() {
      return entries;
    }

    /**
     * Compares this value to another for structural equality.
     *
     * @param other the object to compare, which may be {@code null}
     * @return {@code true} when the other object has the same value
     */
    public boolean equals(@Nullable Object other) {
      return other instanceof Replace that && Objects.equals(this.entries, that.entries);
    }

    /**
     * Computes the hash code from the components used by {@link #equals(Object)}.
     *
     * @return the structural hash code
     */
    public int hashCode() {
      return Objects.hash(entries);
    }

    /**
     * Returns a diagnostic label with the value's contents redacted.
     *
     * @return a diagnostic label with redacted contents
     */
    public String toString() {
      return "Replace[redacted]";
    }
  }

  /**
   * Emits ordered entries with inheritDefaultEnv true, layering over the backend default without
   * reading the Java process environment. Instances are immutable.
   *
   * @param entries Ordered immutable entries; duplicates are retained and later entries win under
   *     native normalization.
   */
  public record Overlay(List<EnvironmentEntry> entries) implements Environment {
    /**
     * Snapshots the supplied entries for a backend-default overlay.
     *
     * @param entries Ordered immutable entries; duplicates are retained and later entries win under
     *     native normalization.
     * @throws NullPointerException if {@code entries} or an entry is {@code null}
     */
    public Overlay(List<EnvironmentEntry> entries) {
      entries = List.copyOf(entries);

      this.entries = entries;
    }

    /**
     * Ordered immutable entries; duplicates are retained and later entries win under native
     * normalization.
     *
     * @return ordered immutable entries
     */
    public List<EnvironmentEntry> entries() {
      return entries;
    }

    /**
     * Compares this value to another for structural equality.
     *
     * @param other the object to compare, which may be {@code null}
     * @return {@code true} when the other object has the same value
     */
    public boolean equals(@Nullable Object other) {
      return other instanceof Overlay that && Objects.equals(this.entries, that.entries);
    }

    /**
     * Computes the hash code from the components used by {@link #equals(Object)}.
     *
     * @return the structural hash code
     */
    public int hashCode() {
      return Objects.hash(entries);
    }

    /**
     * Returns a diagnostic label with the value's contents redacted.
     *
     * @return a diagnostic label with redacted contents
     */
    public String toString() {
      return "Overlay[redacted]";
    }
  }
}
