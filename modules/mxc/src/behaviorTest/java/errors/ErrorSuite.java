package io.github.izuloom.korda.mxc.tests;

import static io.github.izuloom.korda.mxc.tests.TestSupport.*;

import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.internal.errors.NativeErrorReader;
import io.github.izuloom.korda.mxc.internal.errors.NativeStrings;
import io.github.izuloom.korda.mxc.internal.ffi.generated.NativeGateway;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Real Rust errors plus controlled malformed native-detail translation cases. */
@SuppressWarnings("restricted")
public final class ErrorSuite {
    /** Prevents construction of the standalone native error suite. */
    private ErrorSuite() {}
    /**
     * Checks status mapping, bounded diagnostic copying and concurrent native error allocation and
     * release.
     */
    public static void main(String[] arguments) throws Exception {
        int[] statuses = {1,2,3,4,5,6,7,8,9,10,11,12,100,101,102,103};
        ErrorCode[] codes = {ErrorCode.MALFORMED_REQUEST, ErrorCode.UNSUPPORTED_CONTAINMENT,
                ErrorCode.UNSUPPORTED_PHASE, ErrorCode.BACKEND_UNAVAILABLE, ErrorCode.MALFORMED_ID,
                ErrorCode.STALE_ID, ErrorCode.NOT_PROVISIONED, ErrorCode.NOT_STARTED,
                ErrorCode.ALREADY_STARTED, ErrorCode.ALREADY_STOPPED, ErrorCode.POLICY_VALIDATION, ErrorCode.BACKEND_ERROR,
                ErrorCode.NATIVE_NULL_ARGUMENT, ErrorCode.NATIVE_INVALID_UTF8, ErrorCode.NATIVE_PANIC, ErrorCode.CONSENT_PERSISTENCE};
        for (int i = 0; i < statuses.length; i++) check(NativeErrorReader.code(statuses[i]) == codes[i], "Exact native status mapping");
        expect(IllegalArgumentException.class, () -> NativeErrorReader.code(0));
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment detail = NativeErrorReader.allocate(arena);
            detail.set(ValueLayout.ADDRESS, NativeGateway.offset("MxcErrorDetail", "message_utf8"), arena.allocateFrom("secret-password"));
            detail.set(ValueLayout.ADDRESS, NativeGateway.offset("MxcErrorDetail", "operation_utf8"), arena.allocateFrom(""));
            detail.set(ValueLayout.ADDRESS, NativeGateway.offset("MxcErrorDetail", "native_code_utf8"), arena.allocateFrom("secret-native-code"));
            var error = NativeErrorReader.exception(654321, detail);
            check(error.code() == ErrorCode.INTERNAL_ERROR, "Unknown nonzero status is a protocol error");
            var copied = error.nativeDetail().orElseThrow();
            check(copied.status() == 654321 && copied.message().orElseThrow().equals("secret-password"), "Raw native status and diagnostic remain available deliberately");
            check(copied.operation().orElseThrow().isEmpty() && copied.remediation().isEmpty(), "Empty and absent fields are distinct");
            StringWriter diagnostic = new StringWriter();
            error.printStackTrace(new PrintWriter(diagnostic));
            check(!diagnostic.toString().contains("secret") && !error.toString().contains("secret")
                    && !copied.toString().contains("secret"), "Default diagnostics redact secret native fields");
            MemorySegment invalid = arena.allocate(8).fill((byte) 0);
            invalid.set(ValueLayout.JAVA_BYTE, 0, (byte) 0xff);
            detail.set(ValueLayout.ADDRESS, 0, invalid);
            check(expect(MxcException.class, () -> NativeErrorReader.copy(1, detail)).code() == ErrorCode.INTERNAL_ERROR,
                    "Malformed UTF-8 has controlled protocol failure");
            expect(IllegalArgumentException.class, () -> NativeStrings.input(arena, "bad\0input"));
            expect(IllegalArgumentException.class, () -> NativeStrings.input(arena, "\ud800"));
        }
        for (boolean invalidText : List.of(false, true)) {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment out = arena.allocate(ValueLayout.ADDRESS);
                MemorySegment error = NativeErrorReader.allocate(arena);
                int status = NativeGateway.mxc_spawn_json(NativeStrings.input(arena, "{invalid"), 0, out, error);
                check(status == 1 && out.get(ValueLayout.ADDRESS, 0).address() == 0, "Obtain a genuine Rust-owned detail");
                if (invalidText) {
                    MemorySegment message = error.get(ValueLayout.ADDRESS, NativeGateway.offset("MxcErrorDetail", "message_utf8"));
                    message.reinterpret(1).set(ValueLayout.JAVA_BYTE, 0, (byte) 0xff);
                    check(expect(MxcException.class, () -> NativeErrorReader.checkAndFree(status, error)).code()
                            == ErrorCode.INTERNAL_ERROR, "Invalid native UTF-8 preserves the translation failure");
                } else {
                    NativeErrorReader.checkAndFree(0, error);
                }
                assertReleased(error);
            }
        }
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> work = new ArrayList<>();
            for (int worker = 0; worker < 8; worker++) {
                final int identity = worker;
                work.add(pool.submit(() -> {
                    for (int iteration = 0; iteration < 64; iteration++) actualFailure(identity, iteration);
                }));
            }
            for (Future<?> item : work) item.get();
        }
        passed("Real engine error ownership and redaction");
    }

    /**
     * Exercises a real failed native operation and checks copied details before freeing the native error
     * fields.
     */
    private static void actualFailure(int identity, int iteration) {
        String secret = "worker-" + identity + "-request-" + iteration;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment out = arena.allocate(ValueLayout.ADDRESS).fill((byte) 0);
            MemorySegment error = NativeErrorReader.allocate(arena);
            // The real parser reports the location of this deliberately malformed object.
            // Give every concurrent request a different location to detect mixed error storage.
            String request = "\n".repeat(identity) + " ".repeat(iteration) + "{invalid-" + secret;
            int status = NativeGateway.mxc_spawn_json(NativeStrings.input(arena, request), 0, out, error);
            check(status == 1 && out.get(ValueLayout.ADDRESS, 0).address() == 0, "Malformed request produces no process handle");
            MxcException translated = expect(MxcException.class, () -> NativeErrorReader.checkAndFree(status, error));
            var detail = translated.nativeDetail().orElseThrow();
            check(detail.status() == status, "Rust numeric error survives translation and cleanup");
            String location = "line " + (identity + 1) + " column " + (iteration + 2);
            check(detail.message().orElseThrow().endsWith(location), "Copied error belongs to its own request after destruction");
            check(!translated.getMessage().contains(secret), "Default diagnostic never contains request text");
            assertReleased(error);
        }
    }

    /** Confirms that native cleanup cleared the pointers to all owned diagnostic strings. */
    private static void assertReleased(MemorySegment error) {
        for (String field : List.of("message_utf8", "operation_utf8", "native_code_utf8", "remediation_utf8")) {
            check(error.get(ValueLayout.ADDRESS, NativeGateway.offset("MxcErrorDetail", field)).address() == 0,
                    "The Rust destructor cleared its owned diagnostic field");
        }
    }
}
