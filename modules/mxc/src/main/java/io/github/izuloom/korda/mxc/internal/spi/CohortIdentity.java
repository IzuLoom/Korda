package io.github.izuloom.korda.mxc.internal.spi;

import java.util.Objects;

/** Immutable compile-time product identity shared by stable and Dev code. */
public record CohortIdentity(
    String sdkVersion, String upstreamCommit, String abiSha256, String schemaSha256) {
  /** Validates the version, source commit and generated contract digests for the loaded cohort. */
  public CohortIdentity {
    Objects.requireNonNull(sdkVersion);
    Objects.requireNonNull(upstreamCommit);
    Objects.requireNonNull(abiSha256);
    Objects.requireNonNull(schemaSha256);
  }
}
