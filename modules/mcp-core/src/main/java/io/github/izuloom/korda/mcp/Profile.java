package io.github.izuloom.korda.mcp;

/**
 * Explicit MCP protocol generation selected by a caller or endpoint without cross-profile
 * negotiation, implicit defaults, or retry downgrade.
 *
 * <p>Wire representations use exact enum constant names and never ordinal values.
 */
public enum Profile {
    /** Selects per-request protocol metadata on the {@code 2026-07-28} generation. */
    MODERN_20260728,

    /** Selects the initialization handshake lifecycle on the {@code 2025-11-25} generation. */
    LEGACY_20251125
}
