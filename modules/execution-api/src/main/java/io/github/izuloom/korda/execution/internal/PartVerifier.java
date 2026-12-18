package io.github.izuloom.korda.execution.internal;

import io.github.izuloom.korda.execution.CallContext;
import io.github.izuloom.korda.execution.TransferRow;
import io.github.izuloom.korda.execution.TransferStore;
import io.github.izuloom.korda.workspace.BlobRef;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Objects;

/**
 * Streaming part and whole-object SHA-256 verifier for multipart transfers using fixed 4 MiB parts
 * and 64 KiB read buffers without buffering complete objects on the heap.
 */
public final class PartVerifier {
    private static final int STREAM_BUFFER_BYTES = 65_536;

    /** Prevents instantiation of this stateless verifier. */
    private PartVerifier() {}

    /**
     * Verifies that {@code bytes} has the exact expected length for {@code index} in an object of
     * {@code totalLength} and matches the lowercase SHA-256 {@code expectedDigest}.
     *
     * @param totalLength total declared object length in bytes
     * @param index zero-based part index
     * @param bytes copied part bytes
     * @param expectedDigest caller-supplied lowercase SHA-256 hex digest
     * @param traceId trace identifier for error reporting
     */
    public static void verifyPartBytes(
            long totalLength, int index, byte[] bytes, String expectedDigest, String traceId) {
        int expectedLength;
        try {
            expectedLength = Validation.expectedTransferPartLength(totalLength, index);
        } catch (IllegalArgumentException ex) {
            throw Errors.of("INVALID_SPEC", traceId);
        }
        if (bytes.length != expectedLength) {
            throw Errors.of("INTEGRITY_FAILURE", traceId);
        }
        String actualDigest = ExecutionCodec.sha256Hex(bytes);
        if (!actualDigest.equals(expectedDigest)) {
            throw Errors.of("INTEGRITY_FAILURE", traceId);
        }
    }

    /**
     * Compares an already-staged part stream against {@code candidate} byte-for-byte, always
     * closing the opened stream.
     *
     * @param store receiving transfer store
     * @param row current transfer row
     * @param index staged part index
     * @param candidate candidate part bytes
     * @param ctx authorized caller context
     * @return {@code true} if the staged bytes are identical to {@code candidate}
     */
    public static boolean matchesStagedPart(
            TransferStore store, TransferRow row, int index, byte[] candidate, CallContext ctx) {
        byte[] buf = new byte[STREAM_BUFFER_BYTES];
        int offset = 0;
        try (InputStream in = store.openPart(row.state().id(), row.revision(), index, ctx)) {
            if (in == null) {
                throw Errors.of("INTEGRITY_FAILURE", ctx.traceId());
            }
            while (true) {
                int read = in.read(buf);
                if (read < 0) {
                    break;
                }
                if (offset + read > candidate.length) {
                    return false;
                }
                for (int i = 0; i < read; i++) {
                    if (buf[i] != candidate[offset + i]) {
                        return false;
                    }
                }
                offset += read;
            }
            return offset == candidate.length;
        } catch (IOException ex) {
            throw Errors.of("INTEGRITY_FAILURE", ctx.traceId());
        }
    }

    /**
     * Streams all parts of {@code row} in strict numeric order ({@code 0..partCount - 1}) using
     * 64 KiB buffers, verifying per-part lengths, total byte length, and complete SHA-256 digest
     * against {@code row.spec().blob()}.
     *
     * @param store receiving transfer store
     * @param row transfer row ready for commit
     * @param ctx authorized caller context
     * @return verified {@link BlobRef} matching {@code row.spec().blob()}
     */
    public static BlobRef verifyCompleteTransfer(
            TransferStore store, TransferRow row, CallContext ctx) {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(row, "row");
        BlobRef expected = row.spec().blob();
        long expectedTotal = expected.length();
        int partCount = Validation.transferPartCount(expectedTotal);

        if (row.state().present().size() != partCount) {
            throw Errors.of("INTEGRITY_FAILURE", ctx.traceId());
        }
        for (int i = 0; i < partCount; i++) {
            if (!row.state().present().contains(i)) {
                throw Errors.of("INTEGRITY_FAILURE", ctx.traceId());
            }
        }

        MessageDigest digest = ExecutionCodec.newSha256();
        long observedTotal = 0L;
        byte[] buf = new byte[STREAM_BUFFER_BYTES];
        for (int i = 0; i < partCount; i++) {
            int expectedPartLen = Validation.expectedTransferPartLength(expectedTotal, i);
            long partBytes = 0L;
            try (InputStream in = store.openPart(row.state().id(), row.revision(), i, ctx)) {
                if (in == null) {
                    throw Errors.of("INTEGRITY_FAILURE", ctx.traceId());
                }
                while (true) {
                    int read = in.read(buf);
                    if (read < 0) {
                        break;
                    }
                    partBytes = Math.addExact(partBytes, read);
                    if (partBytes > expectedPartLen) {
                        throw Errors.of("INTEGRITY_FAILURE", ctx.traceId());
                    }
                    digest.update(buf, 0, read);
                }
            } catch (IOException ex) {
                throw Errors.of("INTEGRITY_FAILURE", ctx.traceId());
            }
            if (partBytes != expectedPartLen) {
                throw Errors.of("INTEGRITY_FAILURE", ctx.traceId());
            }
            observedTotal = Math.addExact(observedTotal, partBytes);
        }

        if (observedTotal != expectedTotal) {
            throw Errors.of("INTEGRITY_FAILURE", ctx.traceId());
        }
        String wholeDigest = ExecutionCodec.toHex(digest.digest());
        if (!wholeDigest.equals(expected.digest())) {
            throw Errors.of("INTEGRITY_FAILURE", ctx.traceId());
        }
        return expected;
    }
}
