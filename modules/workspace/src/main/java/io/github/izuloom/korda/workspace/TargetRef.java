package io.github.izuloom.korda.workspace;

import io.github.izuloom.korda.workspace.internal.SegmentRules;

/**
 * Identifies one concrete target device, application, and instance tuple.
 *
 * <p>Each identifier is validated independently as 1 to 128 ASCII letters, digits, underscore, or
 * hyphen. A reconnect cannot change this tuple.
 *
 * @param deviceId target device identifier
 * @param applicationId target application identifier
 * @param instanceId target instance identifier
 */
public record TargetRef(String deviceId, String applicationId, String instanceId) {
    /**
     * Validates each target identifier independently before constructing the tuple.
     *
     * @throws NullPointerException if any identifier is null
     * @throws IllegalArgumentException if any identifier violates ASCII identifier syntax
     */
    public TargetRef {
        SegmentRules.requireId(deviceId, "deviceId");
        SegmentRules.requireId(applicationId, "applicationId");
        SegmentRules.requireId(instanceId, "instanceId");
    }

    /**
     * Renders this target reference in redacted form without exposing identifier values.
     *
     * @return {@code "TargetRef[redacted]"}
     */
    @Override
    public final String toString() {
        return "TargetRef[redacted]";
    }
}
