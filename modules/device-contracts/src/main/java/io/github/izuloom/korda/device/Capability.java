package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.FieldLimits;

import java.util.Objects;

/**
 * Immutable mobile-compatible declaration of a single authorized service operation.
 *
 * <p>Service, scope and schema names follow the DEV-C01 dotted ID grammar, {@code methodId} follows
 * the plain ID grammar, and numeric fields are bounded to {@code 1..65535}. Equality and hashing
 * cover all nine fields including progress and cancellation flags. {@link #toString()} is sanitized
 * to the type name.
 */
public final class Capability {
    private final String service;
    private final String methodId;
    private final int version;
    private final String scope;
    private final int maxParallel;
    private final boolean progress;
    private final boolean cancellable;
    private final String inputSchema;
    private final String outputSchema;

    /**
     * Constructs a validated immutable service capability descriptor.
     *
     * @param service dotted service name matching {@code [A-Za-z0-9._-]{1,128}}
     * @param methodId plain method identifier matching {@code [A-Za-z0-9_-]{1,128}}
     * @param version capability version in {@code 1..65535}
     * @param scope dotted authorization scope matching {@code [A-Za-z0-9._-]{1,128}}
     * @param maxParallel maximum concurrent calls in {@code 1..65535}
     * @param progress whether progress notices are supported for this operation
     * @param cancellable whether explicit cancellation is supported for this operation
     * @param inputSchema opaque dotted input schema identifier matching {@code [A-Za-z0-9._-]{1,128}}
     * @param outputSchema opaque dotted output schema identifier matching {@code [A-Za-z0-9._-]{1,128}}
     * @throws NullPointerException if any string argument is null
     * @throws IllegalArgumentException if any string or numeric argument violates DEV-C01 limits
     */
    public Capability(
            String service,
            String methodId,
            int version,
            String scope,
            int maxParallel,
            boolean progress,
            boolean cancellable,
            String inputSchema,
            String outputSchema) {
        this.service = FieldLimits.requireDottedId(service, "service");
        this.methodId = FieldLimits.requirePlainId(methodId, "methodId");
        this.version = FieldLimits.requirePositiveUint16(version, "version");
        this.scope = FieldLimits.requireDottedId(scope, "scope");
        this.maxParallel = FieldLimits.requirePositiveUint16(maxParallel, "maxParallel");
        this.progress = progress;
        this.cancellable = cancellable;
        this.inputSchema = FieldLimits.requireDottedId(inputSchema, "inputSchema");
        this.outputSchema = FieldLimits.requireDottedId(outputSchema, "outputSchema");
    }

    /**
     * Returns the dotted service name.
     *
     * @return validated service name
     */
    public String service() {
        return service;
    }

    /**
     * Returns the plain method identifier.
     *
     * @return validated method identifier
     */
    public String methodId() {
        return methodId;
    }

    /**
     * Returns the capability version number in {@code 1..65535}.
     *
     * @return capability version
     */
    public int version() {
        return version;
    }

    /**
     * Returns the dotted authorization scope required for invocation.
     *
     * @return validated authorization scope
     */
    public String scope() {
        return scope;
    }

    /**
     * Returns the declared maximum parallel invocation cap in {@code 1..65535}.
     *
     * @return maximum concurrent invocations
     */
    public int maxParallel() {
        return maxParallel;
    }

    /**
     * Returns whether this capability supports progress notifications.
     *
     * @return {@code true} if progress notices are enabled
     */
    public boolean progress() {
        return progress;
    }

    /**
     * Returns whether this capability supports explicit cancellation requests.
     *
     * @return {@code true} if explicit cancellation is enabled
     */
    public boolean cancellable() {
        return cancellable;
    }

    /**
     * Returns the opaque immutable input schema name.
     *
     * @return validated input schema identifier
     */
    public String inputSchema() {
        return inputSchema;
    }

    /**
     * Returns the opaque immutable output schema name.
     *
     * @return validated output schema identifier
     */
    public String outputSchema() {
        return outputSchema;
    }

    /**
     * Compares all nine fields of this capability descriptor, including both flags.
     *
     * @param other candidate object for equality comparison
     * @return {@code true} if {@code other} is a {@code Capability} with identical fields
     */
    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Capability that)) {
            return false;
        }
        return version == that.version
                && maxParallel == that.maxParallel
                && progress == that.progress
                && cancellable == that.cancellable
                && service.equals(that.service)
                && methodId.equals(that.methodId)
                && scope.equals(that.scope)
                && inputSchema.equals(that.inputSchema)
                && outputSchema.equals(that.outputSchema);
    }

    /**
     * Computes a hash code from all nine capability fields.
     *
     * @return hash code consistent with {@link #equals(Object)}
     */
    @Override
    public int hashCode() {
        return Objects.hash(
                service, methodId, version, scope, maxParallel, progress, cancellable, inputSchema, outputSchema);
    }

    /**
     * Returns a sanitized type-name representation omitting capability metadata.
     *
     * @return {@code "Capability"}
     */
    @Override
    public String toString() {
        return "Capability";
    }
}
