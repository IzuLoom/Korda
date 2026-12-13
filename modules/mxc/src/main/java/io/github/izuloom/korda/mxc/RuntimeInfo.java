package io.github.izuloom.korda.mxc;

import java.nio.file.Path;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Detached verified runtime identity and loader diagnostics; reading it cannot switch the engine
 * cohort. Instances are immutable.
 *
 * @param sdkVersion Exact Java SDK release version.
 * @param nativeVersion Native mxc_version package version, not ABI negotiation.
 * @param upstreamCommit Full upstream commit SHA from the verified runtime manifest.
 * @param abiFingerprint Verified normalized ABI identity.
 * @param runtimeId Selected internal platform identity, linux-x86_64, macos-aarch64 or
 *     windows-x86_64; never a consumer Maven classifier.
 * @param targetTriple Exact Rust target triple for the selected native runtime.
 * @param libraryPath Verified absolute loaded native-library path; explicit diagnostics only.
 * @param nativeImage Whether this execution is the Native Image runtime.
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
   * Records the identity and loading location of a runtime.
   *
   * @param sdkVersion Exact Java SDK release version.
   * @param nativeVersion Native mxc_version package version, not ABI negotiation.
   * @param upstreamCommit Full upstream commit SHA from the verified runtime manifest.
   * @param abiFingerprint Verified normalized ABI identity.
   * @param runtimeId Selected internal platform identity, linux-x86_64, macos-aarch64 or
   *     windows-x86_64; never a consumer Maven classifier.
   * @param targetTriple Exact Rust target triple for the selected native runtime.
   * @param libraryPath Verified absolute loaded native-library path; explicit diagnostics only.
   * @param nativeImage Whether this execution is the Native Image runtime.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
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
   * {@return exact Java SDK release version}
   */
  public String sdkVersion() {
    return sdkVersion;
  }

  /**
   * {@return native mxc_version package version, not ABI negotiation}
   */
  public String nativeVersion() {
    return nativeVersion;
  }

  /**
   * {@return full upstream commit SHA from the verified runtime manifest}
   */
  public String upstreamCommit() {
    return upstreamCommit;
  }

  /**
   * {@return verified normalized ABI identity}
   */
  public String abiFingerprint() {
    return abiFingerprint;
  }

  /**
   * Selected internal platform identity, linux-x86_64, macos-aarch64 or windows-x86_64; never a
   * consumer Maven classifier.
   *
   * @return selected internal platform identity, linux-x86_64, macos-aarch64 or windows-x86_64
   */
  public String runtimeId() {
    return runtimeId;
  }

  /**
   * {@return exact Rust target triple for the selected native runtime}
   */
  public String targetTriple() {
    return targetTriple;
  }

  /**
   * Verified absolute loaded native-library path; explicit diagnostics only.
   *
   * @return verified absolute loaded native-library path
   */
  public Path libraryPath() {
    return libraryPath;
  }

  /**
   * Whether this execution is the Native Image runtime.
   *
   * @return {@code true} when the SDK is running in a Native Image executable
   */
  public boolean nativeImage() {
    return nativeImage;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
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
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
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
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "RuntimeInfo[redacted]";
  }
}
