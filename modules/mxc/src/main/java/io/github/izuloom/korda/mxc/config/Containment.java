package io.github.izuloom.korda.mxc.config;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Closed authoring selection for local isolation. Process resolves to Bubblewrap on Linux, Seatbelt
 * on macOS, and ProcessContainer on Windows.
 */
public sealed interface Containment
    permits Containment.Process, Containment.Bubblewrap, Containment.Lxc {
  /**
   * {@return the host process containment selection}
   */
  public static Containment.Process process() {
    return new Process();
  }

  /**
   * {@return an explicit Bubblewrap selection}
   */
  public static Containment.Bubblewrap bubblewrap() {
    return new Bubblewrap();
  }

  /**
   * {@return an explicit LXC selection without allocating a container}
   *
   * @param distribution Required distribution.
   * @param release Required release.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws IllegalArgumentException if either name is empty, contains NUL, is malformed Unicode or
   *     exceeds the UTF-8 budget
   */
  public static Containment.Lxc lxc(String distribution, String release) {
    return new Lxc(distribution, release);
  }

  /**
   * OS-native process containment resolves to Bubblewrap on Linux, Seatbelt on macOS, and
   * ProcessContainer on Windows. Instances are immutable.
   */
  public record Process() implements Containment {
    /**
     * {@inheritDoc}
     */
    @Override
    public boolean equals(@Nullable Object other) {
      return other instanceof Process;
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
      return "Process[]";
    }
  }

  /**
   * Explicit Linux Bubblewrap containment; absence or unusable isolation fails closed. Instances
   * are immutable.
   */
  public record Bubblewrap() implements Containment {
    /**
     * {@inheritDoc}
     */
    @Override
    public boolean equals(@Nullable Object other) {
      return other instanceof Bubblewrap;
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
      return "Bubblewrap[]";
    }
  }

  /**
   * Explicit Linux LXC containment with required distribution and release; no undocumented image
   * choice is made. Distribution and release are nonempty well-formed Unicode strings without NUL.
   * Native backend validation and host prerequisites remain authoritative. Instances are immutable.
   *
   * @param distribution Required nonempty distribution name.
   * @param release Required nonempty release identifier.
   */
  public record Lxc(String distribution, String release) implements Containment {
    /**
     * Distribution and release are nonempty well-formed Unicode strings without NUL. Native backend
     * validation and host prerequisites remain authoritative.
     *
     * @param distribution Required nonempty distribution name.
     * @param release Required nonempty release identifier.
     * @throws NullPointerException if a required argument or collection entry is {@code null}
     * @throws IllegalArgumentException if either name is empty, contains NUL, is malformed Unicode
     *     or exceeds the UTF-8 budget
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
     * {@return required nonempty distribution name}
     */
    public String distribution() {
      return distribution;
    }

    /**
     * {@return required nonempty release identifier}
     */
    public String release() {
      return release;
    }

    /**
     * Compares this value to another for structural equality.
     *
     * @param other the object to compare, which may be {@code null}
     * @return {@code true} when the other object has the same value
     */
    public boolean equals(@Nullable Object other) {
      return other instanceof Lxc that
          && Objects.equals(this.distribution, that.distribution)
          && Objects.equals(this.release, that.release);
    }

    /**
     * Computes the hash code from the components used by {@link #equals(Object)}.
     *
     * @return the structural hash code
     */
    public int hashCode() {
      return Objects.hash(distribution, release);
    }

    /**
     * Returns a diagnostic label with the value's contents redacted.
     *
     * @return a diagnostic label with redacted contents
     */
    public String toString() {
      return "Lxc[redacted]";
    }
  }
}
