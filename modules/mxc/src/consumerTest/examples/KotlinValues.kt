package docs

import io.github.izuloom.korda.mxc.config.ContainerRequest
import io.github.izuloom.korda.mxc.config.Environment
import io.github.izuloom.korda.mxc.config.EnvironmentEntry

/** Encodes a typed request from Kotlin and checks the emitted contract version. */
fun main() {
    val request = ContainerRequest.builder("/usr/bin/printf mxc-example")
        .environment(Environment.replace(listOf(EnvironmentEntry("LANG", "C"))))
        .build()
    check(request.contractVersion() == "1.0.0")
    println(request.toJson())
}
