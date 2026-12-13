package negative;

import io.github.izuloom.korda.mxc.internal.ffi.generated.MxcAbi;

/** Negative compile fixture for application access to internal generated FFM types. */
final class InternalFfm {
  Class<?> implementation = MxcAbi.class;
}
