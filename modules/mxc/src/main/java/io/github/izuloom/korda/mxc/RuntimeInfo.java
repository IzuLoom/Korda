package io.github.izuloom.korda.mxc;

import java.nio.file.Path;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Detached verified runtime identity and loader diagnostics; reading it cannot switch the engine
 * cohort. Validation: Non-null and immutable-value rules apply. Values own defensive immutable
 * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null members
 * and are unmodifiable. No native resource is retained. Immutable values may be freely shared
 * across threads.
 *
 * @param sdkVersion Exact Java SDK release version. Returns the immutable component without native
 *     access.
 * @param nativeVersion Native mxc_version package version, not ABI negotiation. Returns the
 *     immutable component without native access.
 * @param upstreamCommit Full upstream commit SHA from the verified runtime manifest. Returns the
 *     immutable component without native access.
 * @param abiFingerprint Verified normalized ABI identity. Returns the immutable component without
 *     native access.
 * @param runtimeId Selected internal platform identity, linux-x86_64, macos-aarch64 or windows-x86_64; never a
 *     consumer Maven classifier. Returns the immutable component without native access.
 * @param targetTriple Exact Rust target triple for the selected native runtime. Returns the immutable component without
 *     native access.
 * @param libraryPath Verified absolute loaded native-library path; explicit diagnostics only.
 *     Returns the immutable component without native access.
 * @param nativeImage Whether this execution is the Native Image runtime. Returns the immutable
 *     component without native access.
 */
public record RuntimeInfo(
    String sdkVersion,
    String nativeVersion,
    String upstreamCommit,
    String abiFingerprint,
    String runtimeId,
    String targetTriple,
    Path libraryPath,
    boolean nativeImage) {
  /**
   * Creates an immutable value. Non-null and immutable-value rules apply. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param sdkVersion Exact Java SDK release version.
   * @param nativeVersion Native mxc_version package version, not ABI negotiation.
   * @param upstreamCommit Full upstream commit SHA from the verified runtime manifest.
   * @param abiFingerprint Verified normalized ABI identity.
   * @param runtimeId Selected internal platform identity, linux-x86_64, macos-aarch64 or windows-x86_64; never a
   *     consumer Maven classifier.
   * @param targetTriple Exact Rust target triple for the selected native runtime.
   * @param libraryPath Verified absolute loaded native-library path; explicit diagnostics only.
   * @param nativeImage Whether this execution is the Native Image runtime.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public RuntimeInfo(
      String sdkVersion,
      String nativeVersion,
      String upstreamCommit,
      String abiFingerprint,
      String runtimeId,
      String targetTriple,
      Path libraryPath,
      boolean nativeImage) {
    Objects.requireNonNull(sdkVersion, "sdkVersion");
    Objects.requireNonNull(nativeVersion, "nativeVersion");
    Objects.requireNonNull(upstreamCommit, "upstreamCommit");
    Objects.requireNonNull(abiFingerprint, "abiFingerprint");
    Objects.requireNonNull(runtimeId, "runtimeId");
    Objects.requireNonNull(targetTriple, "targetTriple");
    Objects.requireNonNull(libraryPath, "libraryPath");

    this.sdkVersion = sdkVersion;
    this.nativeVersion = nativeVersion;
    this.upstreamCommit = upstreamCommit;
    this.abiFingerprint = abiFingerprint;
    this.runtimeId = runtimeId;
    this.targetTriple = targetTriple;
    this.libraryPath = libraryPath;
    this.nativeImage = nativeImage;
  }

  /**
   * Exact Java SDK release version. Returns the immutable component without native access. Values
   * own defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String sdkVersion() {
    return sdkVersion;
  }

  /**
   * Native mxc_version package version, not ABI negotiation. Returns the immutable component
   * without native access. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String nativeVersion() {
    return nativeVersion;
  }

  /**
   * Full upstream commit SHA from the verified runtime manifest. Returns the immutable component
   * without native access. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String upstreamCommit() {
    return upstreamCommit;
  }

  /**
   * Verified normalized ABI identity. Returns the immutable component without native access. Values
   * own defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String abiFingerprint() {
    return abiFingerprint;
  }

  /**
   * Selected internal platform identity, linux-x86_64, macos-aarch64 or windows-x86_64; never a consumer Maven
   * classifier. Returns the immutable component without native access. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @return the value described above
   */
  public String runtimeId() {
    return runtimeId;
  }

  /**
   * Exact Rust target triple for the selected native runtime. Returns the immutable component without native access.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String targetTriple() {
    return targetTriple;
  }

  /**
   * Verified absolute loaded native-library path; explicit diagnostics only. Returns the immutable
   * component without native access. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Path libraryPath() {
    return libraryPath;
  }

  /**
   * Whether this execution is the Native Image runtime. Returns the immutable component without
   * native access. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public boolean nativeImage() {
    return nativeImage;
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
    return other instanceof RuntimeInfo that
        && Objects.equals(this.sdkVersion, that.sdkVersion)
        && Objects.equals(this.nativeVersion, that.nativeVersion)
        && Objects.equals(this.upstreamCommit, that.upstreamCommit)
        && Objects.equals(this.abiFingerprint, that.abiFingerprint)
        && Objects.equals(this.runtimeId, that.runtimeId)
        && Objects.equals(this.targetTriple, that.targetTriple)
        && Objects.equals(this.libraryPath, that.libraryPath)
        && this.nativeImage == that.nativeImage;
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
    return Objects.hash(
        sdkVersion,
        nativeVersion,
        upstreamCommit,
        abiFingerprint,
        runtimeId,
        targetTriple,
        libraryPath,
        nativeImage);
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
    return "RuntimeInfo[redacted]";
  }
}
