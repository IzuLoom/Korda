package io.github.izuloom.korda.mxc.config;

import java.util.List;

/**
 * Pure Linux policy helpers matching the pinned Rust source. Validation: Non-null and
 * immutable-value rules apply. Helpers return independent immutable path fragments and grant
 * nothing until the caller adds them to a request. Stateless helpers are thread-safe;
 * filesystem/environment reads are snapshots and can become stale before launch.
 */
public final class FilesystemPolicies {
  /**
   * Reads PATH (then Path), plus the exact pinned SDK-variable registry. Split list variables on
   * colon, omit empty entries, lexically resolve against cwd, preserve first-seen order,
   * deduplicate, keep existing directories, and remove the pinned system-critical directory set. No
   * Windows ACL/PowerShell behavior occurs. This overload explicitly snapshots the current host
   * environment. Helpers return independent immutable path fragments and grant nothing until the
   * caller adds them to a request. Stateless helpers are thread-safe; filesystem/environment reads
   * are snapshots and can become stale before launch.
   *
   * @return the observed result described above
   */
  public static FilesystemPolicyFragment availableTools() {
    return availableTools(ambient());
  }

  /**
   * Reads PATH (then Path), plus the exact pinned SDK-variable registry. Split list variables on
   * colon, omit empty entries, lexically resolve against cwd, preserve first-seen order,
   * deduplicate, keep existing directories, and remove the pinned system-critical directory set. No
   * Windows ACL/PowerShell behavior occurs. Uses only the supplied entries. Helpers return
   * independent immutable path fragments and grant nothing until the caller adds them to a request.
   * Stateless helpers are thread-safe; filesystem/environment reads are snapshots and can become
   * stale before launch.
   *
   * @param environment Exact environment snapshot; first matching key follows the Rust lookup rule.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public static FilesystemPolicyFragment availableTools(List<EnvironmentEntry> environment) {
    return io.github.izuloom.korda.mxc.internal.policy.PolicyHelpers.availableTools(
        List.copyOf(environment));
  }

  /**
   * Returns existing HOME/.local/bin and HOME/.local/lib directories as read-only in that order;
   * read-write paths are empty. No home expansion or system-user lookup substitutes for an absent
   * HOME. This overload explicitly snapshots the current host environment. Helpers return
   * independent immutable path fragments and grant nothing until the caller adds them to a request.
   * Stateless helpers are thread-safe; filesystem/environment reads are snapshots and can become
   * stale before launch.
   *
   * @return the observed result described above
   */
  public static FilesystemPolicyFragment userProfile() {
    return userProfile(ambient());
  }

  /**
   * Returns existing HOME/.local/bin and HOME/.local/lib directories as read-only in that order;
   * read-write paths are empty. No home expansion or system-user lookup substitutes for an absent
   * HOME. Uses only the supplied entries. Helpers return independent immutable path fragments and
   * grant nothing until the caller adds them to a request. Stateless helpers are thread-safe;
   * filesystem/environment reads are snapshots and can become stale before launch.
   *
   * @param environment Exact environment snapshot; first matching key follows the Rust lookup rule.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public static FilesystemPolicyFragment userProfile(List<EnvironmentEntry> environment) {
    return io.github.izuloom.korda.mxc.internal.policy.PolicyHelpers.userProfile(
        List.copyOf(environment));
  }

  /**
   * Returns existing TMPDIR as one read-write path, or /tmp only when TMPDIR is absent. A
   * set-but-empty or nonexistent TMPDIR gives an empty fragment; it is not replaced by /tmp. This
   * overload explicitly snapshots the current host environment. Helpers return independent
   * immutable path fragments and grant nothing until the caller adds them to a request. Stateless
   * helpers are thread-safe; filesystem/environment reads are snapshots and can become stale before
   * launch.
   *
   * @return the observed result described above
   */
  public static FilesystemPolicyFragment temporaryFiles() {
    return temporaryFiles(ambient());
  }

  /**
   * Returns existing TMPDIR as one read-write path, or /tmp only when TMPDIR is absent. A
   * set-but-empty or nonexistent TMPDIR gives an empty fragment; it is not replaced by /tmp. Uses
   * only the supplied entries. Helpers return independent immutable path fragments and grant
   * nothing until the caller adds them to a request. Stateless helpers are thread-safe;
   * filesystem/environment reads are snapshots and can become stale before launch.
   *
   * @param environment Exact environment snapshot; first matching key follows the Rust lookup rule.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public static FilesystemPolicyFragment temporaryFiles(List<EnvironmentEntry> environment) {
    return io.github.izuloom.korda.mxc.internal.policy.PolicyHelpers.temporaryFiles(
        List.copyOf(environment));
  }

  private FilesystemPolicies() {}

  private static List<EnvironmentEntry> ambient() {
    return System.getenv().entrySet().stream()
        .map(e -> new EnvironmentEntry(e.getKey(), e.getValue()))
        .toList();
  }
}
