package io.github.izuloom.korda.signalr.internal.wire.json;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Strict BOM-free UTF-8, JSON text content, and Unicode scalar validators for the SignalR JSON Hub body codec.
 */
final class JsonTextValidator {

    /**
     * Prevents instantiation of this stateless validation helper.
     */
    private JsonTextValidator() {}

    /**
     * Returns whether {@code bytes} begins with a prohibited UTF-8 ({@code EF BB BF}) or UTF-16
     * ({@code FE FF}, {@code FF FE}) byte order mark.
     *
     * @param bytes raw unframed JSON body bytes
     * @return {@code true} if a prohibited byte order mark is present at index 0
     */
    static boolean hasBom(byte[] bytes) {
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xEF
                && (bytes[1] & 0xFF) == 0xBB
                && (bytes[2] & 0xFF) == 0xBF) {
            return true;
        }
        if (bytes.length >= 2) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            return (b0 == 0xFE && b1 == 0xFF) || (b0 == 0xFF && b1 == 0xFE);
        }
        return false;
    }

    /**
     * Validates that {@code bytes} contains no prohibited BOM and decodes strictly as UTF-8 with
     * {@link CodingErrorAction#REPORT}.
     *
     * @param bytes raw unframed JSON body bytes
     * @return {@code true} if strictly valid BOM-free UTF-8
     */
    static boolean isValidBomFreeUtf8(byte[] bytes) {
        if (hasBom(bytes)) {
            return false;
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            decoder.decode(ByteBuffer.wrap(bytes));
            return true;
        } catch (CharacterCodingException e) {
            return false;
        }
    }

    /**
     * Verifies that {@code bytes} contains non-whitespace JSON content and rejects raw ASCII control bytes
     * prohibited everywhere in RFC 8259 JSON (including NUL and {@code 0x1E}).
     *
     * @param bytes raw unframed JSON body bytes
     * @return {@code true} if non-blank and free of prohibited raw control bytes
     */
    static boolean hasValidTextContent(byte[] bytes) {
        boolean nonblank = false;
        for (byte b : bytes) {
            if ((b & 0xFF) > 0x20) {
                nonblank = true;
            } else if (b != ' ' && b != '\t' && b != '\n' && b != '\r') {
                return false;
            }
        }
        return nonblank;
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
