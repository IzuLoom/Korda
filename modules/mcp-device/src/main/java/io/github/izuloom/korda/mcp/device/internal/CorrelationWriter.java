package io.github.izuloom.korda.mcp.device.internal;

import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.device.Correlations;
import io.github.izuloom.korda.mcp.device.DeviceOutput;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Validating wrapper around the host {@link Correlations} append port enforcing MCP-02 and MD14
 * state and digest invariants before delegating durable audit writes.
 *
 * <p>Valid states are {@code RESERVED}, {@code SENT}, {@code OBSERVED}, and {@code RECONCILE}.
 * {@code OBSERVED} requires a 64-hex {@code outputDigest} of canonical {@link DeviceOutput} bytes
 * (even for receiptless outputs) and permits an optional verified {@code receiptId}. All other
 * states require both {@code receiptId} and {@code outputDigest} to be empty.
 */
public final class CorrelationWriter {

    /** State appended before calling {@code DeviceClient.call} or invoking a receiver handler. */
    public static final String STATE_RESERVED = "RESERVED";

    /** State appended once outbound handoff or local receiver execution begins. */
    public static final String STATE_SENT = "SENT";

    /** State appended with canonical {@code outputDigest} before resolving a caller. */
    public static final String STATE_OBSERVED = "OBSERVED";

    /** State appended when post-dispatch proof is missing, invalid, oversized or revoked. */
    public static final String STATE_RECONCILE = "RECONCILE";

    private static final Set<String> VALID_STATES = Set.of(
            STATE_RESERVED, STATE_SENT, STATE_OBSERVED, STATE_RECONCILE);

    private final Correlations journal;
    private final DeviceOutputCodec outputCodec = new DeviceOutputCodec();

    /**
     * Creates a validating correlation writer backed by the host {@link Correlations} port.
     *
     * @param journal host append-only correlation journal
     */
    public CorrelationWriter(Correlations journal) {
        this.journal = Objects.requireNonNull(journal, "journal");
    }

    /**
     * Appends a {@code RESERVED} transition with empty {@code receiptId} and {@code outputDigest}.
     *
     * @param identity authenticated caller or attenuated receiver identity
     * @param requestRef opaque MCP request reference
     * @param toolCallId opaque MCP tool call ID
     * @param deviceRequestId hop-local device request ID ({@code U} or {@code W})
     * @param idempotencyKey stable effect key
     * @param digest eight-field DEV-C01 dispatch digest
     * @return stage completing once durably persisted
     */
    public CompletionStage<Void> appendReserved(
            Identity identity,
            String requestRef,
            String toolCallId,
            String deviceRequestId,
            String idempotencyKey,
            String digest) {
        return appendChecked(identity, requestRef, toolCallId, deviceRequestId, idempotencyKey,
                digest, STATE_RESERVED, Optional.empty(), Optional.empty());
    }

    /**
     * Appends a {@code SENT} transition with empty {@code receiptId} and {@code outputDigest}.
     *
     * @param identity authenticated caller or attenuated receiver identity
     * @param requestRef opaque MCP request reference
     * @param toolCallId opaque MCP tool call ID
     * @param deviceRequestId hop-local device request ID ({@code U} or {@code W})
     * @param idempotencyKey stable effect key
     * @param digest eight-field DEV-C01 dispatch digest
     * @return stage completing once durably persisted
     */
    public CompletionStage<Void> appendSent(
            Identity identity,
            String requestRef,
            String toolCallId,
            String deviceRequestId,
            String idempotencyKey,
            String digest) {
        return appendChecked(identity, requestRef, toolCallId, deviceRequestId, idempotencyKey,
                digest, STATE_SENT, Optional.empty(), Optional.empty());
    }

    /**
     * Appends an {@code OBSERVED} transition carrying the lowercase 64-hex SHA-256 of canonical
     * {@code output} bytes and any verified {@code output.receiptId()}.
     *
     * @param identity authenticated caller or attenuated receiver identity
     * @param requestRef opaque MCP request reference
     * @param toolCallId opaque MCP tool call ID
     * @param deviceRequestId hop-local device request ID ({@code U} or {@code W})
     * @param idempotencyKey stable effect key
     * @param digest eight-field DEV-C01 dispatch digest
     * @param output canonical observed {@link DeviceOutput}
     * @return stage completing once durably persisted
     */
    public CompletionStage<Void> appendObserved(
            Identity identity,
            String requestRef,
            String toolCallId,
            String deviceRequestId,
            String idempotencyKey,
            String digest,
            DeviceOutput output) {
        Objects.requireNonNull(output, "output");
        byte[] canonical = outputCodec.encode(output);
        String outputDigest = DispatchDigest.sha256Hex(canonical);
        return appendChecked(identity, requestRef, toolCallId, deviceRequestId, idempotencyKey,
                digest, STATE_OBSERVED, output.receiptId(), Optional.of(outputDigest));
    }

    /**
     * Appends a {@code RECONCILE} transition with empty {@code receiptId} and {@code outputDigest}.
     *
     * @param identity authenticated caller or attenuated receiver identity
     * @param requestRef opaque MCP request reference
     * @param toolCallId opaque MCP tool call ID
     * @param deviceRequestId hop-local device request ID ({@code U} or {@code W})
     * @param idempotencyKey stable effect key
     * @param digest eight-field DEV-C01 dispatch digest
     * @return stage completing once durably persisted
     */
    public CompletionStage<Void> appendReconcile(
            Identity identity,
            String requestRef,
            String toolCallId,
            String deviceRequestId,
            String idempotencyKey,
            String digest) {
        return appendChecked(identity, requestRef, toolCallId, deviceRequestId, idempotencyKey,
                digest, STATE_RECONCILE, Optional.empty(), Optional.empty());
    }

    /**
     * Validates MD14 state/digest/receipt invariants and delegates to {@link Correlations#append}.
     *
     * @param identity authenticated identity
     * @param requestRef MCP request reference
     * @param toolCallId MCP tool call ID
     * @param deviceRequestId device request ID
     * @param idempotencyKey stable effect key
     * @param digest request dispatch digest
     * @param state transition state
     * @param receiptId optional receipt ID
     * @param outputDigest optional canonical output SHA-256 digest
     * @return stage completing on durable commit
     */
    public CompletionStage<Void> appendChecked(
            Identity identity,
            String requestRef,
            String toolCallId,
            String deviceRequestId,
            String idempotencyKey,
            String digest,
            String state,
            Optional<String> receiptId,
            Optional<String> outputDigest) {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(requestRef, "requestRef");
        Objects.requireNonNull(toolCallId, "toolCallId");
        Objects.requireNonNull(deviceRequestId, "deviceRequestId");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey");
        requireSha256Hex(digest, "digest");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(receiptId, "receiptId");
        Objects.requireNonNull(outputDigest, "outputDigest");
        if (!VALID_STATES.contains(state)) {
            throw new IllegalArgumentException("Invalid correlation state");
        }
        if (STATE_OBSERVED.equals(state)) {
            if (outputDigest.isEmpty()) {
                throw new IllegalArgumentException("OBSERVED requires outputDigest");
            }
            requireSha256Hex(outputDigest.get(), "outputDigest");
        } else {
            if (receiptId.isPresent() || outputDigest.isPresent()) {
                throw new IllegalArgumentException(state + " forbids receiptId and outputDigest");
            }
        }
        try {
            CompletionStage<Void> stage = journal.append(
                    identity, requestRef, toolCallId, deviceRequestId, idempotencyKey,
                    digest, state, receiptId, outputDigest);
            if (stage == null) {
                return CompletableFuture.failedFuture(new McpFailure("UNAVAILABLE", "local"));
            }
            return stage;
        } catch (McpFailure failure) {
            return CompletableFuture.failedFuture(failure);
        } catch (Throwable ex) {
            return CompletableFuture.failedFuture(new McpFailure("UNAVAILABLE", "local"));
        }
    }

    /** Validates a lowercase 64-hex SHA-256 string. */
    static void requireSha256Hex(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.length() != 64) {
            throw new IllegalArgumentException(field + " must be 64 lowercase hex digits");
        }
        for (int i = 0; i < 64; i++) {
            char c = value.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) {
                throw new IllegalArgumentException(field + " must be lowercase hexadecimal");
            }
        }
    }
}
