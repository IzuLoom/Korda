package io.github.izuloom.korda.device.jdk;

import java.util.Objects;

/**
 * Immutable sanitized status transition emitted in order by {@link DeviceConnector#events()}.
 *
 * <p>Epoch {@code 0} is reserved for events emitted prior to first registration; thereafter every
 * event carries the last installed positive lease epoch even across disconnects. {@code code} is
 * {@code "OK"} on normal transitions or a safe DEV-C01 problem code on failure, never exposing
 * credentials or raw peer text.
 *
 * @param status lifecycle status reached by this transition
 * @param epoch last installed lease epoch ({@code 0} before initial registration)
 * @param code safe machine code matching {@code [A-Za-z0-9_-]{1,128}}
 */
public record ConnectionEvent(Connection.Status status, long epoch, String code) {

    /**
     * Validates non-null components, nonnegative epoch, and safe DEV-C01 code syntax.
     *
     * @throws NullPointerException if {@code status} or {@code code} is null
     * @throws IllegalArgumentException if {@code epoch < 0} or {@code code} violates plain ID rules
     */
    public ConnectionEvent {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(code, "code");
        if (epoch < 0L) {
            throw new IllegalArgumentException("epoch must be nonnegative");
        }
        if (code.isEmpty() || code.length() > 128) {
            throw new IllegalArgumentException("code length must be in 1..128");
        }
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '_'
                    || c == '-';
            if (!ok) {
                throw new IllegalArgumentException("code contains invalid character");
            }
        }
    }

    /**
     * Returns only the simple type name so transition metadata stays sanitized in diagnostics.
     *
     * @return the constant string {@code "ConnectionEvent"}
     */
    @Override
    public final String toString() {
        return "ConnectionEvent";
    }
}
