package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.FieldLimits;

import java.util.Objects;

/**
 * Authoritative ownership lease binding an endpoint incarnation to its owner node, connection,
 * monotonic positive fencing epoch and positive UTC expiry.
 *
 * @param instance registered endpoint identity
 * @param node owner node identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param connectionId authenticated connection identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param epoch strictly positive monotonic fencing epoch
 * @param expiresMs positive authoritative UTC expiry in milliseconds
 */
public record Lease(Endpoint instance, String node, String connectionId, long epoch, long expiresMs) {
    /**
     * Validates non-null endpoint, node and connection identifiers, and positive epoch and expiry.
     *
     * @throws NullPointerException if {@code instance}, {@code node} or {@code connectionId} is null
     * @throws IllegalArgumentException if identifiers are invalid or {@code epoch <= 0} or
     *     {@code expiresMs <= 0}
     */
    public Lease {
        Objects.requireNonNull(instance, "instance");
        FieldLimits.requirePlainId(node, "node");
        FieldLimits.requirePlainId(connectionId, "connectionId");
        FieldLimits.requirePositiveLong(epoch, "epoch");
        FieldLimits.requirePositiveLong(expiresMs, "expiresMs");
    }

    /**
     * Returns a sanitized type-name representation omitting node and connection metadata.
     *
     * @return {@code "Lease"}
     */
    @Override
    public final String toString() {
        return "Lease";
    }
}
