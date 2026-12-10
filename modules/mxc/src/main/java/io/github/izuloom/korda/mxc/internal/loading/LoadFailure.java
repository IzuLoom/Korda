package io.github.izuloom.korda.mxc.internal.loading;

import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.MxcException;
import java.util.Optional;

final class LoadFailure {
    private LoadFailure() {}

    static MxcException fail(ErrorCode code, String message) {
        return new MxcException(code, message, Optional.empty(), Optional.empty(), Optional.empty());
    }

    static MxcException fail(ErrorCode code, String message, Throwable cause) {
        return new MxcException(code, message, Optional.empty(), Optional.empty(), Optional.of(cause));
    }

    static void require(boolean condition, String message) {
        if (!condition) {
            throw fail(ErrorCode.RUNTIME_MISMATCH, message);
        }
    }
}
