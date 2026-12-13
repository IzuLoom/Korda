package io.github.izuloom.korda.mxc;

import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A resource cleanup observation. A pending cleanup stage is never completed merely because close
 * timed out. Instances are immutable.
 *
 * @param nativeResourcesReleased True only when the operations owned by this report have no active
 *     native calls, sandbox/stream handles, transferred descriptors or borrowed native storage,
 *     including query leases. The deliberately process-wide verified library and loader-cohort
 *     caches are excluded. This does not promise removal of every backend host artifact.
 * @param failures Immutable ordered cleanup failures or warnings requiring attention; this may be
 *     nonempty even when nativeResourcesReleased is true.
 */
public record CleanupReport(boolean nativeResourcesReleased, List<CleanupFailure> failures) {
  /**
   * Records the resource release outcome and snapshots the reported failures.
   *
   * @param nativeResourcesReleased True only when no in-flight native access remains and all
   *     SDK-owned native handles, descriptors and borrowed access have been safely released; this
   *     does not promise removal of every backend host artifact.
   * @param failures Immutable ordered cleanup failures or warnings requiring attention; this may be
   *     nonempty even when nativeResourcesReleased is true.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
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
   * promise removal of every backend host artifact.
   *
   * @return {@code true} when the report owns no outstanding native resources
   */
  public boolean nativeResourcesReleased() {
    return nativeResourcesReleased;
  }

  /**
   * Immutable ordered cleanup failures or warnings requiring attention; this may be nonempty even
   * when nativeResourcesReleased is true.
   *
   * @return the immutable failures and warnings in cleanup order
   */
  public List<CleanupFailure> failures() {
    return failures;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof CleanupReport that
        && this.nativeResourcesReleased == that.nativeResourcesReleased
        && Objects.equals(this.failures, that.failures);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(nativeResourcesReleased, failures);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "CleanupReport[redacted]";
  }

  /**
   * Returns true exactly when nativeResourcesReleased is true and failures is empty.
   *
   * @return {@code true} exactly when nativeResourcesReleased is true and failures is empty
   */
  public boolean succeeded() {
    return nativeResourcesReleased && failures.isEmpty();
  }
}
