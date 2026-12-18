package io.github.izuloom.korda.harness.adk.internal.tool;

import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.ToolCallId;
import io.github.izuloom.korda.harness.ToolKey;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Deterministic SDK-safe tool alias table and {@link ToolCallId} derivation rules.
 *
 * <p>Maps each {@link ToolKey} to {@code k_} plus the first 60 lowercase hex digits of
 * {@code SHA-256(JCS([namespace, name, version]))}, sorted by alias, and rejects any collision or
 * duplicate before dispatch. Derives {@link ToolCallId} as the full lowercase SHA-256 hex digest
 * of {@code JCS(["hns.call.1", runId, originalInvocationId, originalFunctionCallId])}.</p>
 */
public final class ToolAliases {
    /** Reserved ADK confirmation function name that may never be aliased by a registered tool. */
    public static final String ADK_CONFIRMATION_NAME = "adk_request_confirmation";

    private final Map<String, ToolKey> aliasToKey;
    private final Map<ToolKey, String> keyToAlias;

    /** Constructs an immutable bidirectional alias mapping. */
    private ToolAliases(Map<String, ToolKey> aliasToKey, Map<ToolKey, String> keyToAlias) {
        this.aliasToKey = Collections.unmodifiableMap(aliasToKey);
        this.keyToAlias = Collections.unmodifiableMap(keyToAlias);
    }

    /**
     * Computes the deterministic SDK-safe function alias for {@code key}:
     * {@code k_ + SHA-256(JCS([namespace, name, version]))[0..60]}.
     *
     * @param key exact tool key
     * @return deterministic 62-character SDK-safe function name
     */
    public static String aliasOf(ToolKey key) {
        AdkChecks.requireNonNull(key, "key");
        String jcs = AdkChecks.toJcs(List.of(key.namespace(), key.name(), key.version()));
        return "k_" + AdkChecks.sha256Utf8(jcs).substring(0, 60);
    }

    /**
     * Computes the deterministic HNS {@link ToolCallId} from the immutable run, original ADK
     * invocation ID, and original provider function call ID.
     *
     * @param runId originating run identifier
     * @param originalInvocationId original ADK invocation identifier
     * @param originalFunctionCallId original provider function call identifier
     * @return deterministic {@link ToolCallId}
     */
    public static ToolCallId deriveToolCallId(
            RunId runId, String originalInvocationId, String originalFunctionCallId) {
        AdkChecks.requireNonNull(runId, "runId");
        AdkChecks.requireNonBlank(originalInvocationId, "originalInvocationId");
        AdkChecks.requireNonBlank(originalFunctionCallId, "originalFunctionCallId");
        String jcs = AdkChecks.toJcs(List.of(
                "hns.call.1", runId.value(), originalInvocationId, originalFunctionCallId));
        return new ToolCallId(AdkChecks.sha256Utf8(jcs));
    }

    /**
     * Freezes an immutable sorted alias table for {@code keys} using the default alias derivation.
     *
     * @param keys tool keys to freeze
     * @return immutable alias table sorted by alias
     * @throws IllegalArgumentException if duplicate keys, reserved names, or hash collisions occur
     */
    public static ToolAliases freeze(Collection<ToolKey> keys) {
        return freezeWith(keys, ToolAliases::aliasOf);
    }

    /**
     * Freezes an immutable sorted alias table using a custom alias function (enabling collision
     * testing via an explicit seam).
     *
     * @param keys tool keys to freeze
     * @param aliasFunction deterministic alias generator
     * @return immutable alias table sorted by alias
     * @throws IllegalArgumentException if duplicate keys, reserved names, or collisions occur
     */
    public static ToolAliases freezeWith(Collection<ToolKey> keys, Function<ToolKey, String> aliasFunction) {
        AdkChecks.requireNonNull(keys, "keys");
        AdkChecks.requireNonNull(aliasFunction, "aliasFunction");
        Map<String, ToolKey> byAlias = new HashMap<>();
        Map<ToolKey, String> byKey = new HashMap<>();
        for (ToolKey key : keys) {
            AdkChecks.requireNonNull(key, "toolKey");
            if (byKey.containsKey(key)) {
                throw new IllegalArgumentException("Duplicate ToolKey in registration: " + key);
            }
            String alias = AdkChecks.requireNonBlank(aliasFunction.apply(key), "alias");
            if (ADK_CONFIRMATION_NAME.equals(alias)) {
                throw new IllegalArgumentException("Alias collides with reserved confirmation function name");
            }
            ToolKey prior = byAlias.putIfAbsent(alias, key);
            if (prior != null) {
                throw new IllegalArgumentException("Tool alias collision for " + alias);
            }
            byKey.put(key, alias);
        }
        List<String> sortedAliases = new ArrayList<>(byAlias.keySet());
        Collections.sort(sortedAliases);
        Map<String, ToolKey> orderedByAlias = new LinkedHashMap<>(sortedAliases.size() * 2);
        Map<ToolKey, String> orderedByKey = new LinkedHashMap<>(sortedAliases.size() * 2);
        for (String alias : sortedAliases) {
            ToolKey key = byAlias.get(alias);
            orderedByAlias.put(alias, key);
            orderedByKey.put(key, alias);
        }
        return new ToolAliases(orderedByAlias, orderedByKey);
    }

    /** Resolves an SDK alias back to its exact {@link ToolKey}, or empty if unknown. */
    public Optional<ToolKey> resolveKey(String alias) {
        if (alias == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(aliasToKey.get(alias));
    }

    /** Resolves a registered {@link ToolKey} to its SDK alias, or empty if unregistered. */
    public Optional<String> resolveAlias(ToolKey key) {
        if (key == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(keyToAlias.get(key));
    }

    /** Returns the frozen aliases in ascending lexicographic order. */
    public List<String> sortedAliases() {
        return List.copyOf(aliasToKey.keySet());
    }

    /** Returns the frozen keys ordered by ascending alias. */
    public List<ToolKey> orderedKeys() {
        return List.copyOf(aliasToKey.values());
    }
}
