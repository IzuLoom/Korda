package io.github.izuloom.korda.mxc.internal.errors;

import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.internal.ffi.generated.NativeGateway;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/** Strict bounded C-string conversion. Ownership stays at the call site. */
@SuppressWarnings("restricted")
public final class NativeStrings {
    /** Maximum UTF-8 payload copied from a native result string. */
    public static final int MAX_RESULT_BYTES = 4 * 1024 * 1024;
    /** Prevents construction of the native string utility. */
    private NativeStrings() {}

    /** Encodes a valid string as NUL terminated UTF-8 owned by the supplied arena. */
    public static MemorySegment input(Arena arena, String text) {
        requireText(text);
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        MemorySegment result = arena.allocate(bytes.length + 1L);
        MemorySegment.copy(bytes, 0, result, ValueLayout.JAVA_BYTE, 0, bytes.length);
        result.set(ValueLayout.JAVA_BYTE, bytes.length, (byte) 0);
        return result;
    }

    /** Rejects NUL and unpaired surrogates before passing text to native code. */
    public static void requireText(String text) {
        java.util.Objects.requireNonNull(text);
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (current == 0) throw new IllegalArgumentException("Native text cannot contain NUL");
            if (Character.isHighSurrogate(current)) {
                if (++i >= text.length() || !Character.isLowSurrogate(text.charAt(i)))
                    throw new IllegalArgumentException("Malformed UTF-16 native text");
            } else if (Character.isLowSurrogate(current)) {
                throw new IllegalArgumentException("Malformed UTF-16 native text");
            }
        }
    }

    /** Copies a bounded native string, or returns empty for a null pointer. */
    public static Optional<String> optional(MemorySegment pointer) {
        return pointer.address() == 0 ? Optional.empty() : Optional.of(copy(pointer, MAX_RESULT_BYTES));
    }

    /** Copies a borrowed native UTF-8 string within the supplied byte budget and checks its terminator. */
    public static String copy(MemorySegment pointer, int maximumBytes) {
        if (pointer.address() == 0) throw protocol("Native returned an absent required string");
        if (maximumBytes < 0 || maximumBytes > MAX_RESULT_BYTES) throw new IllegalArgumentException("Invalid native text budget");
        MemorySegment bytes = pointer.reinterpret(maximumBytes + 1L);
        int length = 0;
        while (length <= maximumBytes && bytes.get(ValueLayout.JAVA_BYTE, length) != 0) length++;
        if (length > maximumBytes) throw protocol("Native text exceeded the bounded result budget");
        byte[] value = bytes.asSlice(0, length).toArray(ValueLayout.JAVA_BYTE);
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(value)).toString();
        } catch (CharacterCodingException malformed) {
            throw protocol("Native returned malformed UTF-8");
        }
    }

    /** Copies then frees a transferred native string, including when decoding fails. */
    public static String take(MemorySegment pointer) {
        return NativeCleanup.withRelease(pointer, () -> copy(pointer, MAX_RESULT_BYTES), value -> {
            if (value.address() != 0) NativeGateway.mxc_string_free(value);
        });
    }

    /** Creates an internal error describing a native protocol violation without including raw input. */
    public static MxcException protocol(String safeMessage) {
        return new MxcException(ErrorCode.INTERNAL_ERROR, safeMessage,
                Optional.empty(), Optional.empty(), Optional.empty());
    }
}
