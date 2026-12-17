package io.github.izuloom.korda.device;

import java.util.Objects;

/**
 * Typed service operation definition binding DEV-C01 capability metadata to deterministic input
 * and output UTF-8 JSON object codecs.
 *
 * @param <I> decoded input type
 * @param <O> decoded output type
 * @param service dotted service name matching {@code [A-Za-z0-9._-]{1,128}}
 * @param methodId plain method identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param version capability version in {@code 1..65535}
 * @param scope dotted authorization scope matching {@code [A-Za-z0-9._-]{1,128}}
 * @param maxParallel maximum concurrent calls in {@code 1..65535}
 * @param progress whether progress notices are supported
 * @param cancellable whether explicit cancellation is supported
 * @param inputCodec deterministic UTF-8 JSON input codec supplying {@code inputSchema}
 * @param outputCodec deterministic UTF-8 JSON output codec supplying {@code outputSchema}
 */
public record Method<I, O>(
        String service,
        String methodId,
        int version,
        String scope,
        int maxParallel,
        boolean progress,
        boolean cancellable,
        Codec<I> inputCodec,
        Codec<O> outputCodec) {
    /**
     * Validates non-null codecs and applies full {@link Capability} validation to the derived
     * capability descriptor.
     *
     * @throws NullPointerException if any string component, codec or codec schema ID is null
     * @throws IllegalArgumentException if any derived capability field violates DEV-C01 limits
     */
    public Method {
        Objects.requireNonNull(inputCodec, "inputCodec");
        Objects.requireNonNull(outputCodec, "outputCodec");
        new Capability(
                service,
                methodId,
                version,
                scope,
                maxParallel,
                progress,
                cancellable,
                inputCodec.schemaId(),
                outputCodec.schemaId());
    }

    /**
     * Derives the immutable {@link Capability} descriptor with schema identifiers read from the
     * supplied input and output codecs.
     *
     * @return validated capability descriptor for this method
     */
    public Capability capability() {
        return new Capability(
                service,
                methodId,
                version,
                scope,
                maxParallel,
                progress,
                cancellable,
                inputCodec.schemaId(),
                outputCodec.schemaId());
    }

    /**
     * Returns a sanitized type-name representation omitting method metadata and codecs.
     *
     * @return {@code "Method"}
     */
    @Override
    public final String toString() {
        return "Method";
    }
}
