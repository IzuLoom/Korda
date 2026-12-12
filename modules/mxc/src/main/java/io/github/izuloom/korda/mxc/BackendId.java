package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Strongly typed exact backend identifier. Unknown output identifiers remain representable without
 * claiming SDK execution support. Validation: Nonempty well-formed Unicode without NUL; retain
 * unknown names without coercion. Values own defensive immutable copies; byte-array inputs and
 * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
 * native resource is retained. Immutable values may be freely shared across threads.
 *
 * @param wireName Nonempty exact case-sensitive wire identifier. Returns the immutable component
 *     without native access.
 */
public record BackendId(String wireName) {
  /**
   * Creates an immutable value. Nonempty well-formed Unicode without NUL; retain unknown names
   * without coercion. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @param wireName Nonempty exact case-sensitive wire identifier.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public BackendId(String wireName) {
    Objects.requireNonNull(wireName, "wireName");
    Values.text(wireName, false, true);
    this.wireName = wireName;
  }

  /**
   * Nonempty exact case-sensitive wire identifier. Returns the immutable component without native
   * access. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String wireName() {
    return wireName;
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
    return other instanceof BackendId that && Objects.equals(this.wireName, that.wireName);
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
    return Objects.hash(wireName);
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
    return "BackendId[redacted]";
  }

  /**
   * Known wire identifier bubblewrap. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  public static final BackendId BUBBLEWRAP = new BackendId("bubblewrap");

  /**
   * Known wire identifier lxc. Values own defensive immutable copies; byte-array inputs and outputs
   * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   */
  public static final BackendId LXC = new BackendId("lxc");

  /**
   * Known wire identifier hyperlight. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  public static final BackendId HYPERLIGHT = new BackendId("hyperlight");

  /**
   * Known wire identifier processcontainer. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   */
  public static final BackendId PROCESS_CONTAINER = new BackendId("processcontainer");

  /**
   * Known wire identifier seatbelt. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  public static final BackendId SEATBELT = new BackendId("seatbelt");

  /**
   * Known wire identifier wslc. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  public static final BackendId WSLC = new BackendId("wslc");

  /**
   * Known wire identifier isolation_session. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   */
  public static final BackendId ISOLATION_SESSION = new BackendId("isolation_session");

  /**
   * Known wire identifier windows_sandbox. Values own defensive immutable copies; byte-array inputs
   * and outputs are cloned. Collections preserve order, reject null members and are unmodifiable.
   * No native resource is retained. Immutable values may be freely shared across threads.
   */
  public static final BackendId WINDOWS_SANDBOX = new BackendId("windows_sandbox");

  /**
   * Known wire identifier microvm. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  public static final BackendId MICRO_VM = new BackendId("microvm");

  /**
   * Known wire identifier w365_agents. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   */
  public static final BackendId W365_AGENTS = new BackendId("w365_agents");

  /**
   * Known wire identifier vm. Values own defensive immutable copies; byte-array inputs and outputs
   * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   */
  public static final BackendId VM = new BackendId("vm");
}
