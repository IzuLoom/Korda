package io.github.izuloom.korda.signalr.internal.wire.json;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;

/**
 * Strict BOM-free UTF-8 decoding and Unicode scalar validation for JSON Hub bodies.
 */
final class JsonTextValidator {

    /**
     * Prevents instantiation of this stateless validation helper.
     */
    private JsonTextValidator() {}

    /**
     * Decodes exactly the remaining bytes as strict UTF-8, rejecting an initial byte order mark.
     * A fresh decoder reports malformed input and the duplicate leaves the caller's position unchanged.
     *
     * @param bytes bounded unframed body
     * @return decoded text, or {@code null} for invalid UTF-8 or a prohibited BOM
     */
    static String decodeBomFreeUtf8(ByteBuffer bytes) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(bytes.duplicate()).toString();
            return text.startsWith("\uFEFF") ? null : text;
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /**
     * Validates that every UTF-16 code unit in {@code text} represents a valid Unicode scalar value with no lone
     * high or low surrogates.
     *
     * @param text decoded Java string
     * @return {@code true} if all code units form valid Unicode scalar values
     */
    static boolean hasOnlyUnicodeScalars(String text) {
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(text.charAt(i + 1))) {
                    return false;
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return false;
            }
        }
        return true;
    }
}
