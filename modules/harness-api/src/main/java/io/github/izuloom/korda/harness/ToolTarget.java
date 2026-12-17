package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Host-bound logical placement reference identifying where a tool executes, never an executable filesystem path.
 *
 * @param deviceId non-blank host-assigned device identifier
 * @param applicationId non-blank host-assigned application identifier
 * @param instanceId non-blank host-assigned instance identifier
 */
public record ToolTarget(String deviceId, String applicationId, String instanceId) {
    /**
     * Validates that {@code deviceId}, {@code applicationId}, and {@code instanceId} are non-blank UTF-8 strings.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if any component is blank or contains unpaired surrogates
     */
    public ToolTarget {
        Validation.requireNonBlank(deviceId, "deviceId");
        Validation.requireNonBlank(applicationId, "applicationId");
        Validation.requireNonBlank(instanceId, "instanceId");
    }
}
