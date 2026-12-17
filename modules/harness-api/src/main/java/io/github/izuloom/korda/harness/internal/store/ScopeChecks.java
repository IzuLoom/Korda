package io.github.izuloom.korda.harness.internal.store;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.HarnessException;
import io.github.izuloom.korda.harness.Problem;
import io.github.izuloom.korda.harness.StoreScope;
import io.github.izuloom.korda.harness.internal.CanonicalJson;
import io.github.izuloom.korda.harness.internal.Validation;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Partition digest calculation, authorization gating, safe problem construction, and scoped cursor
 * registry shared across all {@code harness-api} runtime services.
 */
public final class ScopeChecks {
    /** Default cursor retention window (15 minutes). */
    public static final Duration DEFAULT_CURSOR_TTL = Duration.ofMinutes(15);

    /** Default page size when callers do not supply an explicit limit. */
    public static final int DEFAULT_PAGE_LIMIT = 50;

    /** Maximum permitted page size across all list and stream APIs. */
    public static final int MAX_PAGE_LIMIT = 200;

    /** Prevents instantiation of this static utility class. */
    private ScopeChecks() {
        throw new UnsupportedOperationException("Static utility class");
    }

    /**
     * Computes the lowercase hexadecimal SHA-256 partition digest {@code P} over compact RFC 8785
     * UTF-8 JSON {@code [namespace,subject,app]}.
     *
     * @param scope the authenticated store scope
     * @return 64-character lowercase hexadecimal SHA-256 digest
     * @throws NullPointerException if {@code scope} is null
     */
    public static String partitionDigest(StoreScope scope) {
        Validation.requireNonNull(scope, "scope");
        String jcs = CanonicalJson.encodeStringArray(scope.namespace(), scope.subject(), scope.app());
        return Validation.sha256Hex(jcs);
    }

    /**
     * Builds the authenticated {@link StoreScope} for {@code caller} and configured {@code app}.
     *
     * @param caller the authenticated caller context
     * @param app the configured application name from {@code EnginePorts}
     * @return the derived {@link StoreScope}
     * @throws NullPointerException if {@code caller} or {@code app} is null
     */
    public static StoreScope scopeFor(CallContext caller, String app) {
        Validation.requireNonNull(caller, "caller");
        Validation.requireNonBlank(app, "app");
        return new StoreScope(caller.namespace(), caller.subject(), app);
    }

    /**
     * Verifies that a requested application identifier matches the harness's configured application.
     *
     * @param requestedApp the app requested in a command or filter
     * @param configuredApp the app configured in {@code EnginePorts}
     * @param traceId safe correlation identifier
     * @throws HarnessException with code {@code DENIED} if the apps do not match
     */
    public static void requireMatchingApp(String requestedApp, String configuredApp, String traceId) {
        Validation.requireNonBlank(requestedApp, "requestedApp");
        Validation.requireNonBlank(configuredApp, "configuredApp");
        if (!configuredApp.equals(requestedApp)) {
            throw exception("DENIED", "Requested application does not match configured harness scope", false, traceId);
        }
    }

    /**
     * Compares two strings by unsigned UTF-8 byte order (binary collation).
     *
     * @param left the first string
     * @param right the second string
     * @return negative, zero, or positive according to unsigned UTF-8 byte order
     */
    public static int compareUtf8Unsigned(String left, String right) {
        Validation.requireNonNull(left, "left");
        Validation.requireNonNull(right, "right");
        return Arrays.compareUnsigned(
                left.getBytes(StandardCharsets.UTF_8),
                right.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Computes the authorization resource digest over canonical {@code [operation,P,typedInput]}.
     *
     * @param operation the exact public interface and method name (e.g. {@code "Runs.submit"})
     * @param partitionDigest the 64-character partition digest {@code P}
     * @param typedInput the canonical HNS-01 representation of typed inputs without caller
     * @return 64-character lowercase hex SHA-256 digest
     */
    public static String resourceDigest(String operation, String partitionDigest, Object typedInput) {
        Validation.requireNonBlank(operation, "operation");
        Validation.requireSha256(partitionDigest, "partitionDigest");
        Object input = typedInput == null ? List.of() : typedInput;
        return Validation.sha256Hex(CanonicalJson.encode(List.of(operation, partitionDigest, input)));
    }

    /**
     * Constructs a safe {@link Problem} containing only allowlisted metadata and no raw user content.
     *
     * @param code stable uppercase ASCII problem code
     * @param message safe diagnostic message
     * @param retryable whether a read-only retry may succeed
     * @param traceId correlation identifier (defaults to {@code "system"} if null or blank)
     * @return the constructed {@link Problem}
     */
    public static Problem problem(String code, String message, boolean retryable, String traceId) {
        String safeTrace = (traceId == null || traceId.isBlank()) ? "system" : traceId;
        return new Problem(code, message, retryable, Optional.empty(), safeTrace, Map.of());
    }

    /**
     * Constructs a safe {@link Problem} with allowlisted key/value details.
     *
     * @param code stable uppercase ASCII problem code
     * @param message safe diagnostic message
     * @param retryable whether a read-only retry may succeed
     * @param traceId correlation identifier
     * @param details allowlisted non-sensitive diagnostic details
     * @return the constructed {@link Problem}
     */
    public static Problem problem(
            String code,
            String message,
            boolean retryable,
            String traceId,
            Map<String, String> details) {
        String safeTrace = (traceId == null || traceId.isBlank()) ? "system" : traceId;
        return new Problem(code, message, retryable, Optional.empty(), safeTrace, details);
    }

    /**
     * Constructs a {@link HarnessException} with a safe {@link Problem}.
     *
     * @param code stable uppercase ASCII problem code
     * @param message safe diagnostic message
     * @param retryable whether a read-only retry may succeed
     * @param traceId correlation identifier
     * @return the constructed {@link HarnessException}
     */
    public static HarnessException exception(String code, String message, boolean retryable, String traceId) {
        return new HarnessException(problem(code, message, retryable, traceId));
    }

    /**
     * Returns an already-failed {@link CompletionStage} carrying a safe {@link HarnessException}.
     *
     * @param <T> target stage result type
     * @param code stable uppercase ASCII problem code
     * @param message safe diagnostic message
     * @param retryable whether a read-only retry may succeed
     * @param traceId correlation identifier
     * @return failed stage
     */
    public static <T> CompletionStage<T> failedStage(String code, String message, boolean retryable, String traceId) {
        return CompletableFuture.failedFuture(exception(code, message, retryable, traceId));
    }

    /**
     * Returns an already-failed {@link CompletionStage} wrapping {@code failure}.
     *
     * @param <T> target stage result type
     * @param failure the cause
     * @param traceId safe correlation identifier if {@code failure} is not already a {@link HarnessException}
     * @return failed stage
     */
    public static <T> CompletionStage<T> failedFrom(Throwable failure, String traceId) {
        Throwable unwrapped = unwrap(failure);
        if (unwrapped instanceof HarnessException he) {
            return CompletableFuture.failedFuture(he);
        }
        return failedStage("INTERNAL", "Operation failed", false, traceId);
    }

    /**
     * Unwraps common async wrapper exceptions ({@link java.util.concurrent.CompletionException} and
     * {@link java.util.concurrent.ExecutionException}) to recover the root cause.
     *
     * @param throwable the caught throwable
     * @return the unwrapped cause
     */
    public static Throwable unwrap(Throwable throwable) {
        Throwable cur = throwable;
        while (cur != null && cur.getCause() != null
                && (cur instanceof java.util.concurrent.CompletionException
                        || cur instanceof java.util.concurrent.ExecutionException)) {
            cur = cur.getCause();
        }
        return cur;
    }

    /**
     * Checks caller deadline against {@code clock} and authorizes the operation via
     * {@link AgentDriver#permits(String, String, CallContext)}.
     *
     * @param driver the trusted agent driver performing policy evaluation
     * @param clock the borrowed clock
     * @param operation exact public interface and method name
     * @param app the configured application name
     * @param typedInput canonical HNS-01 representation of inputs without caller
     * @param caller the authenticated caller context
     * @return stage resolving to the authenticated {@link StoreScope} or failing with
     *         {@code DEADLINE_EXCEEDED} or {@code DENIED}
     */
    public static CompletionStage<StoreScope> authorize(
            AgentDriver driver,
            Clock clock,
            String operation,
            String app,
            Object typedInput,
            CallContext caller) {
        Validation.requireNonNull(driver, "driver");
        Validation.requireNonNull(clock, "clock");
        Validation.requireNonBlank(operation, "operation");
        Validation.requireNonBlank(app, "app");
        Validation.requireNonNull(caller, "caller");

        Instant now = clock.instant();
        if (!now.isBefore(caller.deadline())) {
            return failedStage("DEADLINE_EXCEEDED", "Caller deadline has expired", false, caller.traceId());
        }
        StoreScope scope = scopeFor(caller, app);
        String p = partitionDigest(scope);
        String digest = resourceDigest(operation, p, typedInput);
        CompletionStage<Boolean> permitStage;
        try {
            permitStage = driver.permits(operation, digest, caller);
        } catch (RuntimeException e) {
            return failedStage("DENIED", "Authorization denied", false, caller.traceId());
        }
        if (permitStage == null) {
            return failedStage("DENIED", "Authorization denied", false, caller.traceId());
        }
        return permitStage.handle((allowed, err) -> {
            if (err != null || !Boolean.TRUE.equals(allowed)) {
                throw exception("DENIED", "Authorization denied for " + operation, false, caller.traceId());
            }
            if (!clock.instant().isBefore(caller.deadline())) {
                throw exception("DEADLINE_EXCEEDED", "Caller deadline expired during authorization", false, caller.traceId());
            }
            return scope;
        });
    }

    /**
     * Checks caller deadline and invokes {@link AgentDriver#permits(String, String, CallContext)},
     * mapping denial to {@code NOT_FOUND} when resource existence must not be disclosed.
     *
     * @param driver the trusted agent driver
     * @param clock the borrowed clock
     * @param operation exact public interface and method name
     * @param app the configured application name
     * @param typedInput canonical input representation
     * @param caller the authenticated caller
     * @return stage resolving to {@code true} if permitted or {@code false} if denied
     */
    public static CompletionStage<Boolean> checkPermitted(
            AgentDriver driver,
            Clock clock,
            String operation,
            String app,
            Object typedInput,
            CallContext caller) {
        Validation.requireNonNull(driver, "driver");
        Validation.requireNonNull(clock, "clock");
        Validation.requireNonBlank(operation, "operation");
        Validation.requireNonBlank(app, "app");
        Validation.requireNonNull(caller, "caller");
        if (!clock.instant().isBefore(caller.deadline())) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        StoreScope scope = scopeFor(caller, app);
        String p = partitionDigest(scope);
        String digest = resourceDigest(operation, p, typedInput);
        CompletionStage<Boolean> permitStage;
        try {
            permitStage = driver.permits(operation, digest, caller);
        } catch (RuntimeException e) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        if (permitStage == null) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        return permitStage.handle((allowed, err) -> err == null && Boolean.TRUE.equals(allowed));
    }

    /**
     * Bounded registry of 192-bit opaque cursors stored strictly by SHA-256 hash of the bearer token.
     */
    public static final class CursorRegistry {
        private final Clock clock;
        private final ConcurrentHashMap<String, CursorEntry> tokens = new ConcurrentHashMap<>();

        /**
         * Creates a cursor registry backed by {@code clock}.
         *
         * @param clock the borrowed clock controlling cursor expiry
         */
        public CursorRegistry(Clock clock) {
            this.clock = Validation.requireNonNull(clock, "clock");
        }

        /**
         * Issues a new 192-bit opaque cursor bound to the given partition, collection, grant revision,
         * filter digest, snapshot watermark, and position.
         *
         * @param partitionDigest partition digest {@code P}
         * @param collection logical stream or collection name
         * @param grantRevision caller grant revision at issuance
         * @param filterDigest SHA-256 of the query filter parameters
         * @param watermark immutable snapshot watermark
         * @param positionKey exclusive last returned key (or empty string)
         * @param seq exclusive last returned sequence number
         * @param ttl optional override TTL (defaults to 15 minutes)
         * @return newly issued opaque {@link Cursor}
         */
        public Cursor issue(
                String partitionDigest,
                String collection,
                long grantRevision,
                String filterDigest,
                long watermark,
                String positionKey,
                long seq,
                Duration ttl) {
            Validation.requireSha256(partitionDigest, "partitionDigest");
            Validation.requireNonBlank(collection, "collection");
            Validation.requireNonNegative(grantRevision, "grantRevision");
            Validation.requireSha256(filterDigest, "filterDigest");
            Validation.requireNonNegative(watermark, "watermark");
            Validation.requireNonNull(positionKey, "positionKey");
            Validation.requireNonNegative(seq, "seq");
            Duration effectiveTtl = ttl == null ? DEFAULT_CURSOR_TTL : ttl;
            Instant expiresAt = clock.instant().plus(effectiveTtl);
            String token = Validation.randomToken192();
            String tokenHash = Validation.sha256Hex(token);
            tokens.put(tokenHash, new CursorEntry(
                    partitionDigest, collection, grantRevision, filterDigest, watermark, positionKey, seq, expiresAt));
            return new Cursor(token);
        }

        /**
         * Resolves a caller-supplied cursor against the expected scope, collection, filter, and grant revision.
         *
         * @param cursor the caller-supplied cursor
         * @param partitionDigest expected partition digest {@code P}
         * @param collection expected collection or stream name
         * @param grantRevision caller's current grant revision
         * @param filterDigest expected filter digest
         * @return resolution outcome indicating empty, valid, expired, or denied
         */
        public CursorResolution resolve(
                Cursor cursor,
                String partitionDigest,
                String collection,
                long grantRevision,
                String filterDigest) {
            Validation.requireNonNull(cursor, "cursor");
            if (cursor.value().isEmpty()) {
                return CursorResolution.empty();
            }
            String tokenHash = Validation.sha256Hex(cursor.value());
            CursorEntry entry = tokens.get(tokenHash);
            if (entry == null) {
                return CursorResolution.denied();
            }
            if (!entry.partitionDigest().equals(partitionDigest)
                    || !entry.collection().equals(collection)
                    || !entry.filterDigest().equals(filterDigest)
                    || entry.grantRevision() != grantRevision) {
                return CursorResolution.denied();
            }
            if (!clock.instant().isBefore(entry.expiresAt())) {
                return CursorResolution.expired(entry);
            }
            return CursorResolution.valid(entry);
        }

        /**
         * Explicitly expires a previously issued cursor token (used when retention compacts or a test expires a cursor).
         *
         * @param cursor the cursor to expire
         */
        public void expire(Cursor cursor) {
            Validation.requireNonNull(cursor, "cursor");
            if (!cursor.value().isEmpty()) {
                String tokenHash = Validation.sha256Hex(cursor.value());
                tokens.computeIfPresent(tokenHash, (k, existing) -> new CursorEntry(
                        existing.partitionDigest(),
                        existing.collection(),
                        existing.grantRevision(),
                        existing.filterDigest(),
                        existing.watermark(),
                        existing.positionKey(),
                        existing.seq(),
                        Instant.EPOCH));
            }
        }
    }

    /**
     * Stored metadata bound to an issued opaque cursor hash.
     *
     * @param partitionDigest partition digest {@code P}
     * @param collection collection or stream name
     * @param grantRevision caller grant revision at issuance
     * @param filterDigest filter digest
     * @param watermark immutable snapshot watermark
     * @param positionKey exclusive last key
     * @param seq exclusive last sequence
     * @param expiresAt UTC expiry instant
     */
    public record CursorEntry(
            String partitionDigest,
            String collection,
            long grantRevision,
            String filterDigest,
            long watermark,
            String positionKey,
            long seq,
            Instant expiresAt) {}

    /**
     * Result status for cursor resolution.
     */
    public enum CursorStatus {
        /** Caller provided the empty origin cursor. */
        EMPTY,
        /** Cursor matched scope, collection, filter, grant revision, and expiry. */
        VALID,
        /** Cursor matched scope and grant revision, but has expired past its retention window. */
        EXPIRED,
        /** Cursor is unknown, belongs to another scope/collection/filter, or has a stale grant revision. */
        DENIED
    }

    /**
     * Outcome of resolving an opaque cursor.
     *
     * @param status the resolution status
     * @param entry optional bound metadata present for {@link CursorStatus#VALID} and {@link CursorStatus#EXPIRED}
     */
    public record CursorResolution(CursorStatus status, Optional<CursorEntry> entry) {
        /**
         * Returns the empty-cursor resolution.
         *
         * @return empty resolution
         */
        public static CursorResolution empty() {
            return new CursorResolution(CursorStatus.EMPTY, Optional.empty());
        }

        /**
         * Returns a valid cursor resolution carrying {@code entry}.
         *
         * @param entry the bound cursor entry
         * @return valid resolution
         */
        public static CursorResolution valid(CursorEntry entry) {
            return new CursorResolution(CursorStatus.VALID, Optional.of(entry));
        }

        /**
         * Returns an expired cursor resolution carrying {@code entry}.
         *
         * @param entry the expired cursor entry
         * @return expired resolution
         */
        public static CursorResolution expired(CursorEntry entry) {
            return new CursorResolution(CursorStatus.EXPIRED, Optional.of(entry));
        }

        /**
         * Returns a denied cursor resolution revealing no stored metadata.
         *
         * @return denied resolution
         */
        public static CursorResolution denied() {
            return new CursorResolution(CursorStatus.DENIED, Optional.empty());
        }
    }
}
