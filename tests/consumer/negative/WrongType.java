import io.github.izuloom.korda.mxc.config.ContainerRequest;

final class WrongType {
  Object request() {
    return ContainerRequest.builder("true").containment("bubblewrap").build();
  }
}
