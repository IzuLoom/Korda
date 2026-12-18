package io.github.izuloom.korda.mcp.device;

import java.time.Instant;
import java.util.Objects;

/**
 * Immutable opaque local grant reference issued by {@link BridgeAuthority#issue} for one exact
 * combination of principal, target endpoint, {@code mcp.invoke} capability, effect key, dispatch
 * digest, policy version and transmitted deadline.
 *
 * <p>Conveys no reusable bearer credential. {@code expiresAt} must cover the transmitted deadline
 * and remain live at admission. {@link #toString()} returns only {@code "DeviceGrant"}.
 *
 * @param grantRef opaque host grant reference matching {@code [A-Za-z0-9_-]{1,128}}
 * @param expiresAt exclusive UTC expiration instant covering the transmitted deadline
 */
public record DeviceGrant(String grantRef, Instant expiresAt) {

    /**
     * Validates non-null components and opaque grant reference syntax synchronously.
     *
     * @throws NullPointerException if {@code grantRef} or {@code expiresAt} is null
     * @throws IllegalArgumentException if {@code grantRef} violates opaque identifier syntax
     */
    public DeviceGrant {
        Objects.requireNonNull(grantRef, "grantRef");
        Objects.requireNonNull(expiresAt, "expiresAt");
        DeviceInput.validateOpaqueId(grantRef, "grantRef");
    }

    /**
     * Returns only the simple type name so grant references never appear in logs or diagnostics.
     *
     * @return the constant string {@code "DeviceGrant"}
     */
    @Override
    public final String toString() {
        return "DeviceGrant";
    }
}
