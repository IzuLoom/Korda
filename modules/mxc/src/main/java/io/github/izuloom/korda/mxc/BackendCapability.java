package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Strongly typed exact native capability name; unknown names survive output decoding. Nonempty
 * well-formed Unicode without NUL; retain unknown names without coercion. Instances are immutable.
 *
 * @param wireName Nonempty exact case-sensitive wire identifier.
 */
public record BackendCapability(String wireName) {
  /**
   * Nonempty well-formed Unicode without NUL; retain unknown names without coercion.
   *
   * @param wireName Nonempty exact case-sensitive wire identifier.
   * @throws NullPointerException if {@code wireName} is {@code null}
   * @throws IllegalArgumentException if the wire name is empty, contains NUL, is malformed Unicode
   *     or exceeds the UTF-8 budget
   */
  public BackendCapability(String wireName) {
    Objects.requireNonNull(wireName, "wireName");
    Values.text(wireName, false, true);
    this.wireName = wireName;
  }

  /**
   * Nonempty exact case-sensitive wire identifier.
   *
   * @return the exact case-sensitive wire identifier
   */
  public String wireName() {
    return wireName;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof BackendCapability that && Objects.equals(this.wireName, that.wireName);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(wireName);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "BackendCapability[redacted]";
  }

  /**
   * Known wire identifier captureDenials.
   */
  public static final BackendCapability CAPTURE_DENIALS = new BackendCapability("captureDenials");

  /**
   * Known wire identifier filesystemDeniedPaths.
   */
  public static final BackendCapability FILESYSTEM_DENIED_PATHS =
      new BackendCapability("filesystemDeniedPaths");

  /**
   * Known wire identifier filesystemEnumeratePaths.
   */
  public static final BackendCapability FILESYSTEM_ENUMERATE_PATHS =
      new BackendCapability("filesystemEnumeratePaths");

  /**
   * Known wire identifier ingressHostLoopbackAllow.
   */
  public static final BackendCapability INGRESS_HOST_LOOPBACK_ALLOW =
      new BackendCapability("ingressHostLoopbackAllow");

  /**
   * Known wire identifier proxyEnforcement.
   */
  public static final BackendCapability PROXY_ENFORCEMENT =
      new BackendCapability("proxyEnforcement");

  /**
   * Known wire identifier identitylessLoopbackProxy.
   */
  public static final BackendCapability IDENTITYLESS_LOOPBACK_PROXY =
      new BackendCapability("identitylessLoopbackProxy");
}
