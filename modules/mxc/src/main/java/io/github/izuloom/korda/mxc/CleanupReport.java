package io.github.izuloom.korda.mxc;

import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A resource cleanup observation. A pending cleanup stage is never completed merely because close
 * timed out. Validation: Non-null and immutable-value rules apply. Values own defensive immutable
 * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null members
 * and are unmodifiable. No native resource is retained. Immutable values may be freely shared
 * across threads.
 *
 * @param nativeResourcesReleased True only when the operations owned by this report have no active
 *     native calls, sandbox/stream handles, transferred descriptors or borrowed native storage,
 *     including query leases. The deliberately process-wide verified library and loader-cohort
 *     caches are excluded. This does not promise removal of every backend host artifact. Returns
 *     the immutable component without native access.
 * @param failures Immutable ordered cleanup failures or warnings requiring attention; this may be
 *     nonempty even when nativeResourcesReleased is true. Returns the immutable component without
 *     native access.
 */
public record CleanupReport(boolean nativeResourcesReleased, List<CleanupFailure> failures) {
  /**
   * Creates an immutable value. Non-null and immutable-value rules apply. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param nativeResourcesReleased True only when no in-flight native access remains and all
   *     SDK-owned native handles, descriptors and borrowed access have been safely released; this
   *     does not promise removal of every backend host artifact.
   * @param failures Immutable ordered cleanup failures or warnings requiring attention; this may be
   *     nonempty even when nativeResourcesReleased is true.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public CleanupReport(boolean nativeResourcesReleased, List<CleanupFailure> failures) {
    failures = List.copyOf(failures);

    this.nativeResourcesReleased = nativeResourcesReleased;
    this.failures = failures;
  }

  /**
   * True only when the operations owned by this report have no active native calls, sandbox/stream
   * handles, transferred descriptors or borrowed native storage, including query leases. The
   * deliberately process-wide verified library and loader-cohort caches are excluded. This does not
   * promise removal of every backend host artifact. Returns the immutable component without native
   * access. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public boolean nativeResourcesReleased() {
    return nativeResourcesReleased;
  }

  /**
   * Immutable ordered cleanup failures or warnings requiring attention; this may be nonempty even
   * when nativeResourcesReleased is true. Returns the immutable component without native access.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public List<CleanupFailure> failures() {
    return failures;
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
    return other instanceof CleanupReport that
        && this.nativeResourcesReleased == that.nativeResourcesReleased
        && Objects.equals(this.failures, that.failures);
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
    return Objects.hash(nativeResourcesReleased, failures);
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
    return "CleanupReport[redacted]";
  }

  /**
   * Returns true exactly when nativeResourcesReleased is true and failures is empty. Values own
   * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the value described above
   */
  public boolean succeeded() {
    return nativeResourcesReleased && failures.isEmpty();
  }
}
