package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import java.util.Objects;
import java.util.Optional;

/**
 * Requested resource bounds across seven canonical execution dimensions; absent optionals indicate
 * no specific request rather than an unlimited sentinel.
 *
 * @param cpuQuota optional CPU {@code <quota>/<period>} in microseconds ({@code period} 1000..1000000)
 * @param memoryBytes optional positive decimal memory limit in bytes
 * @param gpuSelector optional registered GPU selector identifier
 * @param pids optional positive decimal process count limit
 * @param diskBytes optional positive decimal disk limit in bytes
 * @param networkPolicy optional network policy ({@code deny} or {@code profile/<sha256>})
 * @param vramBytes optional positive decimal GPU VRAM limit in bytes
 */
public record ResourceRequest(
        Optional<Bound> cpuQuota,
        Optional<Bound> memoryBytes,
        Optional<Bound> gpuSelector,
        Optional<Bound> pids,
        Optional<Bound> diskBytes,
        Optional<Bound> networkPolicy,
        Optional<Bound> vramBytes) {
    /**
     * Validates non-null optionals and dimension-specific bound syntax for every present request.
     *
     * @throws NullPointerException if any optional container is null
     * @throws IllegalArgumentException if any present bound violates its dimension grammar
     */
    public ResourceRequest {
        Objects.requireNonNull(cpuQuota, "cpuQuota");
        Objects.requireNonNull(memoryBytes, "memoryBytes");
        Objects.requireNonNull(gpuSelector, "gpuSelector");
        Objects.requireNonNull(pids, "pids");
        Objects.requireNonNull(diskBytes, "diskBytes");
        Objects.requireNonNull(networkPolicy, "networkPolicy");
        Objects.requireNonNull(vramBytes, "vramBytes");
        cpuQuota.ifPresent(Validation::validateCpuQuota);
        memoryBytes.ifPresent(b -> Validation.requirePositiveDecimalLong(b.value(), "memoryBytes"));
        gpuSelector.ifPresent(b -> Validation.requireId(b.value(), "gpuSelector"));
        pids.ifPresent(b -> Validation.requirePositiveDecimalLong(b.value(), "pids"));
        diskBytes.ifPresent(b -> Validation.requirePositiveDecimalLong(b.value(), "diskBytes"));
        networkPolicy.ifPresent(Validation::validateNetworkPolicy);
        vramBytes.ifPresent(b -> Validation.requirePositiveDecimalLong(b.value(), "vramBytes"));
    }

    /**
     * Renders this resource request in redacted form.
     *
     * @return {@code "ResourceRequest[redacted]"}
     */
    @Override
    public final String toString() {
        return "ResourceRequest[redacted]";
    }
}
