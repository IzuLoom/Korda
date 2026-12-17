package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.FieldLimits;

import java.util.Objects;

/**
 * Immutable mobile-compatible identity of a device, installed application and running incarnation
 * within one trusted tenant.
 *
 * <p>All three identifiers are case-sensitive plain DEV-C01 Wire v1 IDs and participate in equality
 * and hashing. {@link #toString()} is sanitized to the type name.
 */
public final class Endpoint {
    private final String deviceId;
    private final String applicationId;
    private final String instanceId;

    /**
     * Constructs a validated immutable endpoint identity.
     *
     * @param deviceId stable device identifier matching {@code [A-Za-z0-9_-]{1,128}}
     * @param applicationId installed application identifier matching {@code [A-Za-z0-9_-]{1,128}}
     * @param instanceId running incarnation identifier matching {@code [A-Za-z0-9_-]{1,128}}
     * @throws NullPointerException if any identifier is null
     * @throws IllegalArgumentException if any identifier violates the DEV-C01 plain ID grammar
     */
    public Endpoint(String deviceId, String applicationId, String instanceId) {
        this.deviceId = FieldLimits.requirePlainId(deviceId, "deviceId");
        this.applicationId = FieldLimits.requirePlainId(applicationId, "applicationId");
        this.instanceId = FieldLimits.requirePlainId(instanceId, "instanceId");
    }

    /**
     * Returns the stable registered device identifier.
     *
     * @return validated device identifier
     */
    public String deviceId() {
        return deviceId;
    }

    /**
     * Returns the installed application identifier.
     *
     * @return validated application identifier
     */
    public String applicationId() {
        return applicationId;
    }

    /**
     * Returns the running process incarnation identifier.
     *
     * @return validated instance identifier
     */
    public String instanceId() {
        return instanceId;
    }

    /**
     * Compares this endpoint to another object across device, application and instance identifiers.
     *
     * @param other candidate object for equality comparison
     * @return {@code true} if {@code other} is an {@code Endpoint} with identical identifiers
     */
    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Endpoint that)) {
            return false;
        }
        return deviceId.equals(that.deviceId)
                && applicationId.equals(that.applicationId)
                && instanceId.equals(that.instanceId);
    }

    /**
     * Computes a hash code from all three endpoint identifiers.
     *
     * @return hash code consistent with {@link #equals(Object)}
     */
    @Override
    public int hashCode() {
        return Objects.hash(deviceId, applicationId, instanceId);
    }

    /**
     * Returns a sanitized type-name representation omitting endpoint identifiers.
     *
     * @return {@code "Endpoint"}
     */
    @Override
    public String toString() {
        return "Endpoint";
    }
}
