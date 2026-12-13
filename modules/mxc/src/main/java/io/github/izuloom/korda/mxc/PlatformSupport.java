package io.github.izuloom.korda.mxc;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Exact fields of the local C ABI platform-support response. Instances are immutable.
 *
 * @param supported Native current-host SDK tooling support, not a privilege guarantee.
 * @param reason Native explanation when unsupported.
 * @param availableMethods SDK-launchable method names reported by the native function.
 * @param bubblewrapNetwork Absent when Bubblewrap itself is unavailable; present unsupported
 *     differs from absent.
 */
public record PlatformSupport(
    boolean supported,
    Optional<String> reason,
    List<BackendId> availableMethods,
    Optional<BubblewrapNetworkSupport> bubblewrapNetwork) {
  /**
   * Records host tooling support and the methods reported by the native query.
   *
   * @param supported Native current-host SDK tooling support, not a privilege guarantee.
   * @param reason Native explanation when unsupported.
   * @param availableMethods SDK-launchable method names reported by the native function.
   * @param bubblewrapNetwork Absent when Bubblewrap itself is unavailable; present unsupported
   *     differs from absent.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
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
   * {@return native current-host SDK tooling support, not a privilege guarantee}
   */
  public boolean supported() {
    return supported;
  }

  /**
   * {@return native explanation when unsupported}
   */
  public Optional<String> reason() {
    return reason;
  }

  /**
   * {@return SDK-launchable method names reported by the native function}
   */
  public List<BackendId> availableMethods() {
    return availableMethods;
  }

  /**
   * Absent when Bubblewrap itself is unavailable; present unsupported differs from absent.
   *
   * @return Bubblewrap network support, or an empty optional when Bubblewrap is absent
   */
  public Optional<BubblewrapNetworkSupport> bubblewrapNetwork() {
    return bubblewrapNetwork;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof PlatformSupport that
        && this.supported == that.supported
        && Objects.equals(this.reason, that.reason)
        && Objects.equals(this.availableMethods, that.availableMethods)
        && Objects.equals(this.bubblewrapNetwork, that.bubblewrapNetwork);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(supported, reason, availableMethods, bubblewrapNetwork);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "PlatformSupport[redacted]";
  }
}
