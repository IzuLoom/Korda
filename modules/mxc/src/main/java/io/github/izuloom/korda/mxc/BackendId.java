package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Strongly typed exact backend identifier. Unknown output identifiers remain representable without
 * claiming SDK execution support. Nonempty well-formed Unicode without NUL; retain unknown names
 * without coercion. Instances are immutable.
 *
 * @param wireName Nonempty exact case-sensitive wire identifier.
 */
public record BackendId(String wireName) {
  /**
   * Nonempty well-formed Unicode without NUL; retain unknown names without coercion.
   *
   * @param wireName Nonempty exact case-sensitive wire identifier.
   * @throws NullPointerException if {@code wireName} is {@code null}
   * @throws IllegalArgumentException if the wire name is empty, contains NUL, is malformed Unicode
   *     or exceeds the UTF-8 budget
   */
  public BackendId(String wireName) {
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
    return other instanceof BackendId that && Objects.equals(this.wireName, that.wireName);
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
    return "BackendId[redacted]";
  }

  /**
   * Known wire identifier bubblewrap.
   */
  public static final BackendId BUBBLEWRAP = new BackendId("bubblewrap");

  /**
   * Known wire identifier lxc.
   */
  public static final BackendId LXC = new BackendId("lxc");

  /**
   * Known wire identifier hyperlight.
   */
  public static final BackendId HYPERLIGHT = new BackendId("hyperlight");

  /**
   * Known wire identifier processcontainer.
   */
  public static final BackendId PROCESS_CONTAINER = new BackendId("processcontainer");

  /**
   * Known wire identifier seatbelt.
   */
  public static final BackendId SEATBELT = new BackendId("seatbelt");

  /**
   * Known wire identifier wslc.
   */
  public static final BackendId WSLC = new BackendId("wslc");

  /**
   * Known wire identifier isolation_session.
   */
  public static final BackendId ISOLATION_SESSION = new BackendId("isolation_session");

  /**
   * Known wire identifier windows_sandbox.
   */
  public static final BackendId WINDOWS_SANDBOX = new BackendId("windows_sandbox");

  /**
   * Known wire identifier microvm.
   */
  public static final BackendId MICRO_VM = new BackendId("microvm");

  /**
   * Known wire identifier w365_agents.
   */
  public static final BackendId W365_AGENTS = new BackendId("w365_agents");

  /**
   * Known wire identifier vm.
   */
  public static final BackendId VM = new BackendId("vm");
}
