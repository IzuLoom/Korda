import io.github.izuloom.korda.mxc.Mxc

/** Attempts to pass null options to client creation as a negative compile fixture. */
fun nullOptions() = Mxc.create(null)
