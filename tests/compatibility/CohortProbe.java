package io.github.izuloom.korda.mxc.internal.loading;

/** Test-only same-package inspection of actual compiled trust values. */
public final class CohortProbe {
  private CohortProbe() {}

  public static void main(String[] arguments) {
    System.out.println("sdkVersion=" + RuntimeExpectations.SDK_VERSION);
    System.out.println("nativeVersion=" + RuntimeExpectations.NATIVE_VERSION);
    System.out.println("upstreamCommit=" + RuntimeExpectations.UPSTREAM_COMMIT);
    System.out.println("abiManifestSha256=" + RuntimeExpectations.ABI_SHA256);
    System.out.println("schemaSha256=" + RuntimeExpectations.SCHEMA_SHA256);
    RuntimeExpectations.MANIFEST_SHA256.entrySet().stream()
        .sorted(java.util.Map.Entry.comparingByKey())
        .forEach(entry -> System.out.println(entry.getKey() + "=" + entry.getValue()));
  }
}
