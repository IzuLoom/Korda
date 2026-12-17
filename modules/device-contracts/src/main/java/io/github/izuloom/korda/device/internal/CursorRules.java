package io.github.izuloom.korda.device.internal;

import io.github.izuloom.korda.device.Capability;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.ServiceCatalog;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Pure DEV-C01 catalog snapshot ordering, cursor lifetime, page limit and watch overflow rules.
 */
public final class CursorRules {
    /** Cursor validity duration from the original catalog snapshot cut (60 seconds). */
    public static final long CURSOR_TTL_MS = 60_000L;

    /** Maximum queued unconsumed watch deltas per subscription before {@code RESYNC_REQUIRED}. */
    public static final int MAX_WATCH_QUEUE = 128;

    /** Maximum serialized watch delta queue byte budget per subscription (1 MiB). */
    public static final int MAX_WATCH_QUEUE_BYTES = 1_048_576;

    /** Maximum manifests materialized in a single catalog snapshot. */
    public static final int MAX_SNAPSHOT_MANIFESTS = 10_000;

    /** Prevents instantiation of this stateless catalog rule utility. */
    private CursorRules() {}

    /**
     * Validates a {@link ServiceCatalog#discover} page limit in {@code 1..100}.
     *
     * @param limit requested maximum entries per page
     * @return validated page limit
     * @throws IllegalArgumentException if {@code limit < 1} or {@code limit > 100}
     */
    public static int requireDiscoverLimit(int limit) {
        if (limit < 1 || limit > FieldLimits.MAX_CATALOG_PAGE_LIMIT) {
            throw new IllegalArgumentException("Catalog discover limit must be in 1..100");
        }
        return limit;
    }

    /**
     * Checks whether a catalog cursor cut at {@code cutMs} has expired at {@code nowMs}
     * (inclusive at {@code nowMs >= cutMs + 60000}).
     *
     * @param cutMs UTC timestamp when the original snapshot cut was taken
     * @param nowMs current authoritative UTC timestamp
     * @return {@code true} if the cursor is expired
     */
    public static boolean isCursorExpired(long cutMs, long nowMs) {
        return nowMs - cutMs >= CURSOR_TTL_MS;
    }

    /**
     * Filters a manifest to capabilities matching {@code service} and sorts them by
     * {@code (service, methodId, version)}, returning {@code null} when no capability matches.
     *
     * @param manifest source published manifest
     * @param service requested dotted service identifier
     * @return filtered manifest with sorted capabilities, or {@code null} if empty
     */
    public static Manifest filterManifestForService(Manifest manifest, String service) {
        Objects.requireNonNull(manifest, "manifest");
        FieldLimits.requireDottedId(service, "service");
        List<Capability> matched = new ArrayList<>();
        for (Capability cap : manifest.methods()) {
            if (cap.service().equals(service)) {
                matched.add(cap);
            }
        }
        if (matched.isEmpty()) {
            return null;
        }
        matched.sort(FieldLimits::compareCapabilities);
        return new Manifest(manifest.instance(), matched, manifest.revision());
    }

    /**
     * Sorts a list of manifests strictly by unsigned ASCII endpoint order
     * {@code (deviceId, applicationId, instanceId)}.
     *
     * @param manifests mutable list of manifests to sort in place
     */
    public static void sortManifestsByEndpoint(List<Manifest> manifests) {
        Objects.requireNonNull(manifests, "manifests");
        manifests.sort((a, b) -> FieldLimits.compareEndpoints(a.instance(), b.instance()));
    }

    /**
     * Creates a sanitized non-retryable {@code RESYNC_REQUIRED} {@link DeviceException}.
     *
     * @param message safe explanation of at most 256 UTF-8 bytes
     * @param traceId trace identifier
     * @return {@code RESYNC_REQUIRED} exception
     */
    public static DeviceException resyncRequired(String message, String traceId) {
        return new DeviceException(new Problem("RESYNC_REQUIRED", message, false, 0L, traceId));
    }
}
