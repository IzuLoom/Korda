package io.github.izuloom.korda.mcp.device;

import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.mcp.ToolDef;
import java.util.Objects;

/**
 * Immutable route binding a single case-sensitive route token to one approved {@link ToolDef} and
 * one exact target {@link Endpoint} incarnation.
 *
 * <p>Route tokens match {@code [A-Za-z0-9_-]{1,64}}. Neither tool arguments nor runtime discovery
 * may substitute an alternative target endpoint after approval. {@link #toString()} returns only
 * {@code "DeviceRoute"}.
 *
 * @param route case-sensitive route token matching {@code [A-Za-z0-9_-]{1,64}}
 * @param definition pinned MCP tool definition validated during bridge registration
 * @param target exact fixed device, application and instance endpoint triple
 */
public record DeviceRoute(String route, ToolDef definition, Endpoint target) {

    /** Maximum route token length in ASCII characters. */
    private static final int MAX_ROUTE_LENGTH = 64;

    /**
     * Validates non-null components and strict ASCII route token syntax synchronously before I/O.
     *
     * @throws NullPointerException if {@code route}, {@code definition} or {@code target} is null
     * @throws IllegalArgumentException if {@code route} does not match {@code [A-Za-z0-9_-]{1,64}}
     */
    public DeviceRoute {
        Objects.requireNonNull(route, "route");
        Objects.requireNonNull(definition, "definition");
        Objects.requireNonNull(target, "target");
        validateRouteToken(route);
    }

    /**
     * Returns only the simple type name so endpoint and tool metadata stay redacted in diagnostics.
     *
     * @return the constant string {@code "DeviceRoute"}
     */
    @Override
    public final String toString() {
        return "DeviceRoute";
    }

    /** Validates {@code [A-Za-z0-9_-]{1,64}} route token grammar. */
    static void validateRouteToken(String token) {
        if (token.isEmpty() || token.length() > MAX_ROUTE_LENGTH) {
            throw new IllegalArgumentException("route length must be in 1..64");
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '_'
                    || c == '-';
            if (!ok) {
                throw new IllegalArgumentException("route contains invalid character");
            }
        }
    }
}
