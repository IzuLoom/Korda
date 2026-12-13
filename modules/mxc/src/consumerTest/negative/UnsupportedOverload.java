import io.github.izuloom.korda.mxc.Mxc;

/** Negative compile fixture for run calls that pass raw commands instead of typed requests. */
final class UnsupportedOverload {
  /** Attempts to pass a string to the typed SDK execution API. */
  Object run(Mxc client) throws Exception {
    return client.run("true");
  }
}
