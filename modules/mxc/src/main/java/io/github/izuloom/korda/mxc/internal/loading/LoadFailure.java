package io.github.izuloom.korda.mxc.internal.loading;

import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.MxcException;
import java.util.Optional;

/** Creates typed SDK errors for invalid or unavailable native runtime resources. */
final class LoadFailure {
    /** Prevents construction of the loader error utility. */
    private LoadFailure() {}

    /** Creates a loader error with the supplied category and safe message. */
    static MxcException fail(ErrorCode code, String message) {
        return new MxcException(code, message, Optional.empty(), Optional.empty(), Optional.empty());
    }

    /** Creates a loader error with the supplied category and underlying cause. */
    static MxcException fail(ErrorCode code, String message, Throwable cause) {
        return new MxcException(code, message, Optional.empty(), Optional.empty(), Optional.of(cause));
    }

    /** Reports a runtime mismatch if a loading invariant fails. */
    static void require(boolean condition, String message) {
        if (!condition) {
            throw fail(ErrorCode.RUNTIME_MISMATCH, message);
        }
    }
}
