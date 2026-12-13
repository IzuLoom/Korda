import io.github.izuloom.korda.mxc.Mxc;

final class UnsupportedOverload {
  Object run(Mxc client) throws Exception {
    return client.run("true");
  }
}
