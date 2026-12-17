package io.github.izuloom.korda.device.internal;

import io.github.izuloom.korda.device.DeviceAuthorizer;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Dispatch;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.Problem;

import java.util.Arrays;
import java.util.Objects;

/**
 * Pure DEV-C01 credential-proof erasure, revocation fencing and cancellation authorization guard
 * rules.
 */
public final class ProofGuard {
    /** Prevents instantiation of this stateless guard utility. */
    private ProofGuard() {}

    /**
     * Erases a temporary caller-owned byte buffer by overwriting all bytes with zero.
     *
     * @param buffer buffer to zero, ignored when {@code null}
     */
    public static void erase(byte[] buffer) {
        if (buffer != null) {
            Arrays.fill(buffer, (byte) 0);
        }
    }

    /**
     * Validates that a principal's revocation fence has not been superseded and credential validity
     * remains live at {@code nowMs}.
     *
     * @param principal verified principal to recheck
     * @param authorityRevocationVersion current authoritative revocation fence
     * @param nowMs current authoritative UTC epoch milliseconds
     * @param traceId trace identifier for sanitized error reporting
     * @throws DeviceException with {@code ACCESS_DENIED} if revoked or expired
     */
    public static void requireLivePrincipal(
            Principal principal, long authorityRevocationVersion, long nowMs, String traceId) {
        Objects.requireNonNull(principal, "principal");
        FieldLimits.requirePlainId(traceId, "traceId");
        if (principal.revocationVersion() < authorityRevocationVersion || nowMs >= principal.validUntilMs()) {
            throw new DeviceException(new Problem(
                    "ACCESS_DENIED", "Principal is revoked or expired", false, 0L, traceId));
        }
    }

    /**
     * Validates preconditions for {@link DeviceAuthorizer#decideCancellation(Dispatch, String)}.
     *
     * <p>Requires a non-null dispatch, a valid safe reason ID, and a cancellable capability.
     *
     * @param original immutable dispatch for the active enforcement hop
     * @param reason safe cancellation reason identifier
     * @throws NullPointerException if {@code original} or {@code reason} is null
     * @throws IllegalArgumentException if {@code reason} violates DEV-C01 plain ID syntax
     * @throws DeviceException with {@code UNSUPPORTED} if the capability is not cancellable
     */
    public static void requireCancellable(Dispatch original, String reason) {
        Objects.requireNonNull(original, "original");
        FieldLimits.requirePlainId(reason, "reason");
        if (!original.method().cancellable()) {
            throw new DeviceException(new Problem(
                    "UNSUPPORTED",
                    "Capability does not support explicit cancellation",
                    false,
                    0L,
                    original.options().traceId()));
        }
    }

    /**
     * Builds a sanitized {@link DeviceException} for a worker-only {@link DeviceAuthorizer}
     * rejecting gateway-only downstream issuance.
     *
     * @param traceId trace identifier from the upstream dispatch
     * @return non-retryable {@code ACCESS_DENIED} exception
     */
    public static DeviceException workerIssuanceDenied(String traceId) {
        return new DeviceException(new Problem(
                "ACCESS_DENIED",
                "Worker-only authorizer cannot issue downstream grants",
                false,
                0L,
                FieldLimits.requirePlainId(traceId, "traceId")));
    }

    /**
     * Builds a sanitized non-retryable {@code ACCESS_DENIED} {@link DeviceException}.
     *
     * @param message safe explanation of at most 256 UTF-8 bytes
     * @param traceId trace identifier
     * @return non-retryable {@code ACCESS_DENIED} exception
     */
    public static DeviceException accessDenied(String message, String traceId) {
        return new DeviceException(new Problem("ACCESS_DENIED", message, false, 0L, traceId));
    }
}
