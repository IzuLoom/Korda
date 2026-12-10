package io.github.izuloom.korda.mxc;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Exact fields of the Linux C ABI platform-support response; Java does not invent Node-only Windows
 * probe fields. Validation: Non-null and immutable-value rules apply. Values own defensive
 * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
 * null members and are unmodifiable. No native resource is retained. Immutable values may be freely
 * shared across threads.
 *
 * @param supported Native current-host SDK tooling support, not a privilege guarantee. Returns the
 *     immutable component without native access.
 * @param reason Native explanation when unsupported. Returns the immutable component without native
 *     access.
 * @param availableMethods SDK-launchable method names reported by the native function. Returns the
 *     immutable component without native access.
 * @param bubblewrapNetwork Absent when Bubblewrap itself is unavailable; present unsupported
 *     differs from absent. Returns the immutable component without native access.
 */
public record PlatformSupport(
    boolean supported,
    Optional<String> reason,
    List<BackendId> availableMethods,
    Optional<BubblewrapNetworkSupport> bubblewrapNetwork) {
  /**
   * Creates an immutable value. Non-null and immutable-value rules apply. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param supported Native current-host SDK tooling support, not a privilege guarantee.
   * @param reason Native explanation when unsupported.
   * @param availableMethods SDK-launchable method names reported by the native function.
   * @param bubblewrapNetwork Absent when Bubblewrap itself is unavailable; present unsupported
   *     differs from absent.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public PlatformSupport(
      boolean supported,
      Optional<String> reason,
      List<BackendId> availableMethods,
      Optional<BubblewrapNetworkSupport> bubblewrapNetwork) {
    Objects.requireNonNull(reason, "reason");
    availableMethods = List.copyOf(availableMethods);
    Objects.requireNonNull(bubblewrapNetwork, "bubblewrapNetwork");

    this.supported = supported;
    this.reason = reason;
    this.availableMethods = availableMethods;
    this.bubblewrapNetwork = bubblewrapNetwork;
  }

  /**
   * Native current-host SDK tooling support, not a privilege guarantee. Returns the immutable
   * component without native access. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public boolean supported() {
    return supported;
  }

  /**
   * Native explanation when unsupported. Returns the immutable component without native access.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<String> reason() {
    return reason;
  }

  /**
   * SDK-launchable method names reported by the native function. Returns the immutable component
   * without native access. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public List<BackendId> availableMethods() {
    return availableMethods;
  }

  /**
   * Absent when Bubblewrap itself is unavailable; present unsupported differs from absent. Returns
   * the immutable component without native access. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public Optional<BubblewrapNetworkSupport> bubblewrapNetwork() {
    return bubblewrapNetwork;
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
    return other instanceof PlatformSupport that
        && this.supported == that.supported
        && Objects.equals(this.reason, that.reason)
        && Objects.equals(this.availableMethods, that.availableMethods)
        && Objects.equals(this.bubblewrapNetwork, that.bubblewrapNetwork);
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
    return Objects.hash(supported, reason, availableMethods, bubblewrapNetwork);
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
    return "PlatformSupport[redacted]";
  }
}
