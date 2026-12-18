package io.github.izuloom.korda.mcp.device;

import io.github.izuloom.korda.mcp.Identity;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

/**
 * Append-only durable audit correlation port partitioning gateway and receiver transitions by
 * {@code (identity.domain(), identity.subjectRef())}.
 *
 * <p>Valid state values are {@code RESERVED}, {@code SENT}, {@code OBSERVED}, and
 * {@code RECONCILE}. {@code OBSERVED} requires {@code outputDigest} (64 lowercase hex SHA-256 of
 * canonical {@link DeviceOutput} bytes, even for receiptless outputs) and permits an optional
 * verified {@code receiptId}. All other states require both {@code receiptId} and
 * {@code outputDigest} to be empty. Exact replays succeed idempotently without regressing head
 * state; conflicting fields fail with {@link io.github.izuloom.korda.mcp.McpFailure}
 * {@code BAD_INPUT}, and storage outages fail with {@code UNAVAILABLE}.
 */
public interface Correlations {

    /**
     * Durably appends one audit correlation transition before completing the returned stage.
     *
     * @param identity authenticated identity supplying domain and subject partition
     * @param requestRef opaque MCP request reference
     * @param toolCallId opaque MCP tool call identifier
     * @param deviceRequestId hop-local 128-bit hex device request ID ({@code U} or {@code W})
     * @param idempotencyKey stable effect idempotency key
     * @param digest lowercase 64-hex DEV-C01 dispatch digest
     * @param state exact transition state ({@code RESERVED}, {@code SENT}, {@code OBSERVED}, {@code RECONCILE})
     * @param receiptId optional verified receipt ID (only permitted on {@code OBSERVED})
     * @param outputDigest lowercase 64-hex SHA-256 of canonical {@link DeviceOutput} bytes (required
     *     on {@code OBSERVED}, forbidden on all other states)
     * @return stage completing once durably persisted
     */
    public CompletionStage<Void> append(
            Identity identity,
            String requestRef,
            String toolCallId,
            String deviceRequestId,
            String idempotencyKey,
            String digest,
            String state,
            Optional<String> receiptId,
            Optional<String> outputDigest);
}
