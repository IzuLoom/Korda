import io.github.izuloom.korda.mxc.config.ContainerRequest;

/** Negative compile fixture for a string passed as a containment policy. */
final class WrongType {
  /** Attempts to configure containment with an unsupported argument type. */
  Object request() {
    return ContainerRequest.builder("true").containment("bubblewrap").build();
  }
}
