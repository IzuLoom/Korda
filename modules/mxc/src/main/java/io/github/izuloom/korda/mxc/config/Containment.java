package io.github.izuloom.korda.mxc.config;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Closed authoring selection for local isolation. Process resolves to Bubblewrap on Linux,
 * Seatbelt on macOS, and ProcessContainer on Windows. Validation: Non-null and immutable-value rules apply. Values own
 * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve order,
 * reject null members and are unmodifiable. No native resource is retained. Immutable values may be
 * freely shared across threads.
 */
public sealed interface Containment
    permits Containment.Process, Containment.Bubblewrap, Containment.Lxc {
  /**
   * Returns the host process containment selection. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @return the observed result described above
   */
  public static Containment.Process process() {
    return new Process();
  }

  /**
   * Returns an explicit Bubblewrap selection. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public static Containment.Bubblewrap bubblewrap() {
    return new Bubblewrap();
  }

  /**
   * Returns an explicit LXC selection without allocating a container. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param distribution Required distribution.
   * @param release Required release.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public static Containment.Lxc lxc(String distribution, String release) {
    return new Lxc(distribution, release);
  }

  /**
   * OS-native process containment resolves to Bubblewrap on Linux, Seatbelt on macOS, and
   * ProcessContainer on Windows.
   * Validation: Non-null and immutable-value rules apply. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  public record Process() implements Containment {
    @Override
    public boolean equals(@Nullable Object other) {
      return other instanceof Process;
    }

    @Override
    public int hashCode() {
      return 0;
    }

    @Override
    public String toString() {
      return "Process[]";
    }
  }

  /**
   * Explicit Linux Bubblewrap containment; absence or unusable isolation fails closed. Validation:
   * Non-null and immutable-value rules apply. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   */
  public record Bubblewrap() implements Containment {
    @Override
    public boolean equals(@Nullable Object other) {
      return other instanceof Bubblewrap;
    }

    @Override
    public int hashCode() {
      return 0;
    }

    @Override
    public String toString() {
      return "Bubblewrap[]";
    }
  }

  /**
   * Explicit Linux LXC containment with required distribution and release; no undocumented image
   * choice is made. Validation: Distribution and release are nonempty well-formed Unicode strings
   * without NUL. Native backend validation and host prerequisites remain authoritative. Values own
   * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @param distribution Required nonempty distribution name. Returns the immutable component
   *     without native access.
   * @param release Required nonempty release identifier. Returns the immutable component without
   *     native access.
   */
  public record Lxc(String distribution, String release) implements Containment {
    /**
     * Creates an immutable value. Distribution and release are nonempty well-formed Unicode strings
     * without NUL. Native backend validation and host prerequisites remain authoritative. Values
     * own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
     * preserve order, reject null members and are unmodifiable. No native resource is retained.
     * Immutable values may be freely shared across threads.
     *
     * @param distribution Required nonempty distribution name.
     * @param release Required nonempty release identifier.
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public Lxc(String distribution, String release) {
      Objects.requireNonNull(distribution, "distribution");
      Objects.requireNonNull(release, "release");
      Values.text(distribution, false, true);
      Values.text(release, false, true);
      this.distribution = distribution;
      this.release = release;
    }

    /**
     * Required nonempty distribution name. Returns the immutable component without native access.
     * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
     * preserve order, reject null members and are unmodifiable. No native resource is retained.
     * Immutable values may be freely shared across threads.
     *
     * @return the value described above
     */
    public String distribution() {
      return distribution;
    }

    /**
     * Required nonempty release identifier. Returns the immutable component without native access.
     * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
     * preserve order, reject null members and are unmodifiable. No native resource is retained.
     * Immutable values may be freely shared across threads.
     *
     * @return the value described above
     */
    public String release() {
      return release;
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
      return other instanceof Lxc that
          && Objects.equals(this.distribution, that.distribution)
          && Objects.equals(this.release, that.release);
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
      return Objects.hash(distribution, release);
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
      return "Lxc[redacted]";
    }
  }
}
