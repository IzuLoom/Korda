import io.github.izuloom.korda.mxc.config.Environment

/** Attempts to pass a null element to the environment API as a negative compile fixture. */
fun nullElement() = Environment.replace(listOf(null))
