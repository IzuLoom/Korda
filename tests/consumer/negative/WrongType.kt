import io.github.izuloom.korda.mxc.config.ContainerRequest

fun wrongType() = ContainerRequest.builder("true").containment("bubblewrap")
