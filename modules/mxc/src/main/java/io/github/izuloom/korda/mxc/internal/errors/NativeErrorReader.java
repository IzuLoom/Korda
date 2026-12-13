package io.github.izuloom.korda.mxc.internal.errors;

import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.NativeErrorDetail;
import io.github.izuloom.korda.mxc.internal.ffi.generated.NativeGateway;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Optional;

/** Lossless copied details with sanitized default diagnostics. */
public final class NativeErrorReader {
    /** Prevents construction of the native error decoder. */
    private NativeErrorReader() {}

    /** Allocates a zeroed native error structure in the caller's arena. */
    public static MemorySegment allocate(Arena arena) {
        return arena.allocate(NativeGateway.layout("MxcErrorDetail")).fill((byte) 0);
    }

    /** Maps a native status value to the corresponding Java error category. */
    public static ErrorCode code(int status) {
        return switch (status) {
            case 1 -> ErrorCode.MALFORMED_REQUEST;
            case 2 -> ErrorCode.UNSUPPORTED_CONTAINMENT;
            case 3 -> ErrorCode.UNSUPPORTED_PHASE;
            case 4 -> ErrorCode.BACKEND_UNAVAILABLE;
            case 5 -> ErrorCode.MALFORMED_ID;
            case 6 -> ErrorCode.STALE_ID;
            case 7 -> ErrorCode.NOT_PROVISIONED;
            case 8 -> ErrorCode.NOT_STARTED;
            case 9 -> ErrorCode.ALREADY_STARTED;
            case 10 -> ErrorCode.ALREADY_STOPPED;
            case 11 -> ErrorCode.POLICY_VALIDATION;
            case 12 -> ErrorCode.BACKEND_ERROR;
            case 100 -> ErrorCode.NATIVE_NULL_ARGUMENT;
            case 101 -> ErrorCode.NATIVE_INVALID_UTF8;
            case 102 -> ErrorCode.NATIVE_PANIC;
            case 103 -> ErrorCode.CONSENT_PERSISTENCE;
            case 0 -> throw new IllegalArgumentException("Native success is not an error code");
            default -> ErrorCode.INTERNAL_ERROR;
        };
    }

    /** Copies the native error fields into an immutable Java value before native release. */
    public static NativeErrorDetail copy(int status, MemorySegment error) {
        if (status == 0) throw new IllegalArgumentException("Success has no error detail");
        return new NativeErrorDetail(status, field(error, "message_utf8"), field(error, "operation_utf8"),
                field(error, "native_code_utf8"), field(error, "remediation_utf8"));
    }

    /** Copies an optional text field from a native error structure. */
    private static Optional<String> field(MemorySegment error, String field) {
        if (error.address() == 0) return Optional.empty();
        return NativeStrings.optional(error.get(ValueLayout.ADDRESS, NativeGateway.offset("MxcErrorDetail", field)));
    }

    /** Constructs a Java exception with a stable description and copied native details. */
    public static MxcException exception(int status, MemorySegment error) {
        ErrorCode code = code(status);
        String message = code == ErrorCode.INTERNAL_ERROR
                ? "MXC returned an unknown status; the native ABI protocol is incompatible"
                : "MXC native operation failed: " + code.name();
        return new MxcException(code, message, Optional.of(copy(status, error)), Optional.empty(), Optional.empty());
    }

    /** Throws if a status without a detail structure indicates failure. */
    public static void check(int status) {
        if (status != 0) throw exception(status, MemorySegment.NULL);
    }

    /** Copy before releasing standalone detail, including malformed partial results. */
    public static void checkAndFree(int status, MemorySegment error) {
        NativeCleanup.withRelease(error, () -> {
            if (status != 0) throw exception(status, error);
            return null;
        }, NativeGateway::mxc_error_detail_free);
    }
}
