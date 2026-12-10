package io.github.izuloom.korda.mxc.config;

import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Exact authoring distinction between backend defaults, replacement and ordered overlay. No
 * implicit host environment merge occurs. Validation: Non-null and immutable-value rules apply.
 * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
 * preserve order, reject null members and are unmodifiable. No native resource is retained.
 * Immutable values may be freely shared across threads.
 */
public sealed interface Environment
    permits Environment.BackendDefault, Environment.Replace, Environment.Overlay {
  /**
   * Returns the omission/default choice. Values own defensive immutable copies; byte-array inputs
   * and outputs are cloned. Collections preserve order, reject null members and are unmodifiable.
   * No native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public static Environment.BackendDefault backendDefault() {
    return new BackendDefault();
  }

  /**
   * Returns replacement semantics; an empty list requests an empty environment. Values own
   * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @param entries Ordered immutable entries; duplicates are retained and later entries win under
   *     native normalization.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public static Environment.Replace replace(List<EnvironmentEntry> entries) {
    return new Replace(entries);
  }

  /**
   * Returns explicit backend-default overlay semantics. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @param entries Ordered immutable entries; duplicates are retained and later entries win under
   *     native normalization.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public static Environment.Overlay overlay(List<EnvironmentEntry> entries) {
    return new Overlay(entries);
  }

  /**
   * Omits process.env and process.inheritDefaultEnv; the pinned backend selects its own default
   * environment. Validation: Non-null and immutable-value rules apply. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   */
  public record BackendDefault() implements Environment {
    @Override
    public boolean equals(@Nullable Object other) {
      return other instanceof BackendDefault;
    }

    @Override
    public int hashCode() {
      return 0;
    }

    @Override
    public String toString() {
      return "BackendDefault[]";
    }
  }

  /**
   * Emits process.env, including an explicitly empty list, with inheritDefaultEnv false.
   * Validation: Non-null and immutable-value rules apply. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @param entries Ordered immutable entries; duplicates are retained and later entries win under
   *     native normalization. Returns the immutable component without native access.
   */
  public record Replace(List<EnvironmentEntry> entries) implements Environment {
    /**
     * Creates an immutable value. Non-null and immutable-value rules apply. Values own defensive
     * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order,
     * reject null members and are unmodifiable. No native resource is retained. Immutable values
     * may be freely shared across threads.
     *
     * @param entries Ordered immutable entries; duplicates are retained and later entries win under
     *     native normalization.
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public Replace(List<EnvironmentEntry> entries) {
      entries = List.copyOf(entries);

      this.entries = entries;
    }

    /**
     * Ordered immutable entries; duplicates are retained and later entries win under native
     * normalization. Returns the immutable component without native access. Values own defensive
     * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order,
     * reject null members and are unmodifiable. No native resource is retained. Immutable values
     * may be freely shared across threads.
     *
     * @return the observed result described above
     */
    public List<EnvironmentEntry> entries() {
      return entries;
    }

    /**
     * Uses structural value equality; arrays compare by content. Null and another type compare
     * false. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
     * Collections preserve order, reject null members and are unmodifiable. No native resource is
     * retained. Immutable values may be freely shared across threads.
     *
     * @param other Compared object, including null.
     * @return the value described above
     */
    public boolean equals(@Nullable Object other) {
      return other instanceof Replace that && Objects.equals(this.entries, that.entries);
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
      return Objects.hash(entries);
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
      return "Replace[redacted]";
    }
  }

  /**
   * Emits ordered entries with inheritDefaultEnv true, layering over the backend default without
   * reading the Java process environment. Validation: Non-null and immutable-value rules apply.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @param entries Ordered immutable entries; duplicates are retained and later entries win under
   *     native normalization. Returns the immutable component without native access.
   */
  public record Overlay(List<EnvironmentEntry> entries) implements Environment {
    /**
     * Creates an immutable value. Non-null and immutable-value rules apply. Values own defensive
     * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order,
     * reject null members and are unmodifiable. No native resource is retained. Immutable values
     * may be freely shared across threads.
     *
     * @param entries Ordered immutable entries; duplicates are retained and later entries win under
     *     native normalization.
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public Overlay(List<EnvironmentEntry> entries) {
      entries = List.copyOf(entries);

      this.entries = entries;
    }

    /**
     * Ordered immutable entries; duplicates are retained and later entries win under native
     * normalization. Returns the immutable component without native access. Values own defensive
     * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order,
     * reject null members and are unmodifiable. No native resource is retained. Immutable values
     * may be freely shared across threads.
     *
     * @return the observed result described above
     */
    public List<EnvironmentEntry> entries() {
      return entries;
    }

    /**
     * Uses structural value equality; arrays compare by content. Null and another type compare
     * false. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
     * Collections preserve order, reject null members and are unmodifiable. No native resource is
     * retained. Immutable values may be freely shared across threads.
     *
     * @param other Compared object, including null.
     * @return the value described above
     */
    public boolean equals(@Nullable Object other) {
      return other instanceof Overlay that && Objects.equals(this.entries, that.entries);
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
      return Objects.hash(entries);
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
      return "Overlay[redacted]";
    }
  }
}
