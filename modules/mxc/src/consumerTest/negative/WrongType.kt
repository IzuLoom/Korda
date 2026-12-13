import io.github.izuloom.korda.mxc.config.ContainerRequest

/** Attempts to pass a string as a containment policy as a negative compile fixture. */
fun wrongType() = ContainerRequest.builder("true").containment("bubblewrap")
