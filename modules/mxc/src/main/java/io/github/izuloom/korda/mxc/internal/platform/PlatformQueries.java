package io.github.izuloom.korda.mxc.internal.platform;

import io.github.izuloom.korda.mxc.AvailableBackend;
import io.github.izuloom.korda.mxc.BackendCapability;
import io.github.izuloom.korda.mxc.BackendId;
import io.github.izuloom.korda.mxc.BubblewrapNetworkSupport;
import io.github.izuloom.korda.mxc.IsolationTier;
import io.github.izuloom.korda.mxc.PlatformSupport;
import io.github.izuloom.korda.mxc.ProxyEnforcement;
import io.github.izuloom.korda.mxc.config.JsonValue;
import io.github.izuloom.korda.mxc.internal.errors.NativeStrings;
import io.github.izuloom.korda.mxc.internal.errors.NativeCleanup;
import io.github.izuloom.korda.mxc.internal.ffi.generated.NativeGateway;
import io.github.izuloom.korda.mxc.internal.lifetime.ClientLifetime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Fresh advisory native discovery; it never launches a workload or installs tools. */
@SuppressWarnings("try")
public final class PlatformQueries {
    private final ClientLifetime lifetime;
    /** Binds platform queries to the client whose lifetime must cover native calls. */
    public PlatformQueries(ClientLifetime lifetime) { this.lifetime = java.util.Objects.requireNonNull(lifetime); }

    /** Queries native platform support and releases its string under a client lease. */
    public PlatformSupport platformSupport() {
        try (var lease = lifetime.query()) {
            try { return parseSupport(NativeStrings.take(NativeGateway.mxc_platform_support_json())); }
            catch (Throwable failure) {
                if (NativeCleanup.unconfirmed(failure)) {
                    lease.retainUnreleased(failure);
                    throw NativeCleanup.detachedFailure(failure);
                }
                throw failure;
            }
        }
    }

    /** Queries the available native backends and releases their JSON under a client lease. */
    public List<AvailableBackend> availableBackends() {
        try (var lease = lifetime.query()) {
            try { return parseBackends(NativeStrings.take(NativeGateway.mxc_available_backends_json())); }
            catch (Throwable failure) {
                if (NativeCleanup.unconfirmed(failure)) {
                    lease.retainUnreleased(failure);
                    throw NativeCleanup.detachedFailure(failure);
                }
                throw failure;
            }
        }
    }

    /** Decodes platform support and optional network information from native JSON. */
    public static PlatformSupport parseSupport(String json) {
        var fields = JsonFields.object(parse(json));
        Optional<BubblewrapNetworkSupport> network = Optional.empty();
        JsonValue networkValue = fields.get("bubblewrapNetwork");
        if (networkValue != null && networkValue != JsonValue.NullValue.INSTANCE) {
            var object = JsonFields.object(networkValue);
            ProxyEnforcement enforcement = switch (JsonFields.string(object.get("proxyEnforcement"))) {
                case "supported" -> ProxyEnforcement.SUPPORTED;
                case "unsupported" -> ProxyEnforcement.UNSUPPORTED;
                default -> throw NativeStrings.protocol("Native proxy capability is incompatible");
            };
            network = Optional.of(new BubblewrapNetworkSupport(enforcement, stringsOrEmpty(object, "warnings")));
        }
        return new PlatformSupport(JsonFields.bool(fields.get("isSupported")),
                JsonFields.optionalString(fields, "reason"),
                JsonFields.strings(fields.get("availableMethods")).stream().map(BackendId::new).toList(), network);
    }

    /** Decodes the backend names, isolation tiers and capabilities reported by native discovery. */
    public static List<AvailableBackend> parseBackends(String json) {
        return JsonFields.array(parse(json)).stream().map(value -> {
            var row = JsonFields.object(value);
            return new AvailableBackend(new BackendId(JsonFields.string(row.get("backend"))),
                    JsonFields.optionalString(row, "tier").map(IsolationTier::new),
                    stringsOrEmpty(row, "capabilities").stream().map(BackendCapability::new).toList(),
                    stringsOrEmpty(row, "warnings"));
        }).toList();
    }

    /** Parses native JSON, converting invalid input to an internal protocol error. */
    public static JsonValue parse(String text) {
        try { return JsonValue.parse(text); }
        catch (IllegalArgumentException invalid) { throw NativeStrings.protocol("Native JSON result is malformed or exceeds its budget"); }
    }

    /** Reads a string list, using an empty list when the native field is absent. */
    private static List<String> stringsOrEmpty(Map<String, JsonValue> object, String field) {
        JsonValue value = object.get(field);
        return value == null ? List.of() : JsonFields.strings(value);
    }
}
