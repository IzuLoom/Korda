package io.github.izuloom.korda.mcp.device;

import java.util.Objects;

/**
 * Immutable wire input carrier for {@code mcp.invoke} v1 carrying the fixed route token, tool
 * version and exact validated inner JSON arguments string.
 *
 * <p>Encoded in declaration order ({@code route}, {@code version}, {@code argumentsJson}) without
 * whitespace outside string literals. Carries no actor, headers, caller credentials, method
 * overrides or raw attachments. {@link #toString()} returns only {@code "DeviceInput"}.
 *
 * @param route case-sensitive route token matching {@code [A-Za-z0-9_-]{1,64}}
 * @param version exact tool key version matching the registered {@link DeviceRoute}
 * @param argumentsJson non-empty validated inner JSON object arguments preserved byte-for-byte
 */
public record DeviceInput(String route, String version, String argumentsJson) {

    /**
     * Validates non-null components, route token grammar, version token grammar and well-formed
     * Unicode scalar text synchronously before I/O.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if any component violates MCP-02 syntax or scalar rules
     */
    public DeviceInput {
        Objects.requireNonNull(route, "route");
        Objects.requireNonNull(version, "version");
        Objects.requireNonNull(argumentsJson, "argumentsJson");
        DeviceRoute.validateRouteToken(route);
        validateOpaqueId(version, "version");
        validateNonEmptyScalarUnicode(argumentsJson, "argumentsJson");
    }

    /**
     * Returns only the simple type name so tool arguments never appear in logs or diagnostics.
     *
     * @return the constant string {@code "DeviceInput"}
     */
    @Override
    public final String toString() {
        return "DeviceInput";
    }

    /** Validates opaque identifier {@code [A-Za-z0-9_-]{1,128}}. */
    static void validateOpaqueId(String value, String field) {
        if (value.isEmpty() || value.length() > 128) {
            throw new IllegalArgumentException(field + " length must be in 1..128");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '_'
                    || c == '-';
            if (!ok) {
                throw new IllegalArgumentException(field + " contains invalid character");
            }
        }
    }

    /** Validates non-empty UTF-16 string free of unpaired surrogates. */
    static void validateNonEmptyScalarUnicode(String value, String field) {
        if (value.isEmpty()) {
            throw new IllegalArgumentException(field + " must not be empty");
        }
        int len = value.length();
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    throw new IllegalArgumentException(field + " contains unpaired high surrogate");
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                throw new IllegalArgumentException(field + " contains unpaired low surrogate");
            }
        }
    }
}
