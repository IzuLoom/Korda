package io.github.izuloom.korda.harness.adk.internal.cloud;

import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.genai.Client;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.HttpRetryOptions;
import io.github.izuloom.korda.harness.adk.AccessGrant;
import io.github.izuloom.korda.harness.adk.CloudProfile;
import io.github.izuloom.korda.harness.adk.IdentitySource;
import io.github.izuloom.korda.harness.adk.Scope;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Single-flight scoped Google Cloud credential cache and explicit enterprise Gen AI {@link Client}
 * factory.
 *
 * <p>Binds each refresh key to {@code (namespace, subject, credentialRef, profileFingerprint,
 * sortedPermissions, grantRevision, deadline)}, refreshes proactively when remaining lifetime is
 * {@code <= 60s}, rejects expired/mismatched grants, closes rejected or late grants, clears all
 * copied token character arrays in {@code finally} blocks, and never falls back to ambient API
 * keys.</p>
 */
public final class CloudIdentity implements AutoCloseable {
    /** Proactive credential refresh window before expiry (60 seconds). */
    public static final Duration REFRESH_MARGIN = Duration.ofSeconds(60);

    private final CloudProfile profile;
    private final String profileFingerprint;
    private final IdentitySource identitySource;
    private final Clock clock;
    private final ConcurrentHashMap<CacheKey, CachedGrant> cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<CacheKey, CompletableFuture<CachedGrant>> inFlight = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    /**
     * Constructs a scoped Google Cloud identity manager without performing I/O.
     *
     * @param profile validated Google Cloud profile
     * @param identitySource borrowed host identity resolver
     * @param clock UTC clock
     */
    public CloudIdentity(CloudProfile profile, IdentitySource identitySource, Clock clock) {
        this.profile = AdkChecks.requireNonNull(profile, "profile");
        this.identitySource = AdkChecks.requireNonNull(identitySource, "identitySource");
        this.clock = AdkChecks.requireNonNull(clock, "clock");
        this.profileFingerprint = computeProfileFingerprint(profile);
    }

    /** Returns the bound {@link CloudProfile}. */
    public CloudProfile profile() {
        return profile;
    }

    /** Returns the immutable SHA-256 fingerprint of the bound {@link CloudProfile}. */
    public String profileFingerprint() {
        return profileFingerprint;
    }

    /**
     * Resolves an unexpired scoped {@link GoogleCredentials} snapshot using single-flight refresh
     * semantics, validating exact scope match and minimum remaining lifetime.
     *
     * @param scope immutable caller scope
     * @param traceId safe correlation trace ID
     * @return stage completing with short-lived {@link GoogleCredentials}
     */
    public CompletionStage<GoogleCredentials> resolveCredentials(Scope scope, String traceId) {
        return resolveGrant(scope, traceId).thenApply(entry -> {
            char[] copied = entry.grant.copyToken();
            try {
                String tokenStr = new String(copied);
                AccessToken accessToken = new AccessToken(tokenStr, Date.from(entry.grant.expiresAt()));
                return GoogleCredentials.create(accessToken);
            } finally {
                Arrays.fill(copied, '\0');
            }
        });
    }

    /**
     * Resolves an owned cached {@link AccessGrant} entry using single-flight refresh per exact key.
     * Exposed internally for unit and concurrency testing (AD-J10).
     */
    public CompletionStage<CachedGrant> resolveGrant(Scope scope, String traceId) {
        AdkChecks.requireNonNull(scope, "scope");
        if (closed.get()) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("CLOSED", "CloudIdentity is closed", false, traceId));
        }
        Instant now = clock.instant();
        if (!scope.deadline().isAfter(now)) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("DEADLINE", "Caller deadline expired before identity resolution", false, traceId));
        }
        CacheKey key = CacheKey.of(scope, profile.credentialRef(), profileFingerprint);
        evictStaleRevisions(scope.namespace(), scope.subject(), scope.grantRevision());

        CachedGrant cached = cache.get(key);
        if (cached != null && isUsable(cached.grant, scope, now)) {
            return CompletableFuture.completedFuture(cached);
        }

        CompletableFuture<CachedGrant> created = new CompletableFuture<>();
        CompletableFuture<CachedGrant> existing = inFlight.putIfAbsent(key, created);
        if (existing != null) {
            return existing.thenCompose(entry -> revalidateForWaiter(entry, scope, traceId));
        }

        // Single-flight owner triggers exactly one IdentitySource.resolve call.
        CompletionStage<AccessGrant> stage;
        try {
            stage = identitySource.resolve(profile.credentialRef(), scope);
        } catch (Throwable t) {
            inFlight.remove(key, created);
            created.completeExceptionally(AdkChecks.failure("DENIED", "Identity resolution threw", false, traceId));
            return created;
        }
        if (stage == null) {
            inFlight.remove(key, created);
            created.completeExceptionally(AdkChecks.failure("DENIED", "Identity source returned null", false, traceId));
            return created;
        }
        stage.whenComplete((grant, err) -> {
            inFlight.remove(key, created);
            if (err != null || grant == null) {
                if (grant != null) {
                    grant.close();
                }
                created.completeExceptionally(AdkChecks.failure("DENIED", "Identity resolution failed", false, traceId));
                return;
            }
            if (closed.get()) {
                grant.close();
                created.completeExceptionally(AdkChecks.failure("CLOSED", "CloudIdentity closed during refresh", false, traceId));
                return;
            }
            Instant resolvedAt = clock.instant();
            if (!matchesExactScope(grant, scope)
                    || !grant.expiresAt().isAfter(resolvedAt)
                    || !scope.deadline().isAfter(resolvedAt)
                    || grant.closed()) {
                grant.close();
                created.completeExceptionally(
                        AdkChecks.failure("DENIED", "Resolved grant is expired or scope-mismatched", false, traceId));
                return;
            }
            CachedGrant newEntry = new CachedGrant(grant, resolvedAt);
            CachedGrant prior = cache.put(key, newEntry);
            if (prior != null && prior != newEntry) {
                prior.grant.close();
            }
            created.complete(newEntry);
        });
        return created.thenCompose(entry -> revalidateForWaiter(entry, scope, traceId));
    }

    /**
     * Builds an explicit enterprise Google Cloud Gen AI {@link Client} configured with single-attempt
     * {@link HttpRetryOptions} (no automatic retries), explicit project/location/API version/timeout,
     * and the resolved scoped {@link GoogleCredentials}.
     */
    public Client buildEnterpriseClient(GoogleCredentials credentials, String traceId) {
        AdkChecks.requireNonNull(credentials, "credentials");
        String expectedHost = profile.location() + "-aiplatform.googleapis.com";
        if (!profile.egressPolicy().approvedHosts().contains(expectedHost)) {
            throw AdkChecks.failure(
                    "EGRESS_DENIED", "Vertex AI regional host not in egressPolicy.approvedHosts", false, traceId);
        }
        int timeoutMs = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, profile.requestTimeout().toMillis()));
        HttpOptions httpOptions = HttpOptions.builder()
                .apiVersion(profile.apiVersion())
                .timeout(timeoutMs)
                .retryOptions(HttpRetryOptions.builder().attempts(1).build())
                .build();
        Client client = Client.builder()
                .enterprise(true)
                .project(profile.project())
                .location(profile.location())
                .credentials(credentials)
                .httpOptions(httpOptions)
                .build();
        if (!client.enterprise() && !client.vertexAI()) {
            client.close();
            throw AdkChecks.failure("EGRESS_DENIED", "Client did not resolve to Google Cloud backend", false, traceId);
        }
        return client;
    }

    /** Closes all cached {@link AccessGrant} tokens and rejects future resolutions. */
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            for (CacheKey k : cache.keySet()) {
                CachedGrant removed = cache.remove(k);
                if (removed != null) {
                    removed.grant.close();
                }
            }
        }
    }

    /** Revalidates exact scope and unexpired state for every single-flight waiter before delivery. */
    private CompletionStage<CachedGrant> revalidateForWaiter(CachedGrant entry, Scope waiterScope, String traceId) {
        Instant now = clock.instant();
        if (closed.get()
                || entry.grant.closed()
                || !matchesExactScope(entry.grant, waiterScope)
                || !entry.grant.expiresAt().isAfter(now)
                || !waiterScope.deadline().isAfter(now)) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("DENIED", "Grant invalid or revoked for waiter scope", false, traceId));
        }
        return CompletableFuture.completedFuture(entry);
    }

    /** Checks whether a cached grant is valid, scope-matched, and outside the 60s refresh window. */
    private static boolean isUsable(AccessGrant grant, Scope scope, Instant now) {
        if (grant.closed() || !matchesExactScope(grant, scope)) {
            return false;
        }
        Instant refreshBoundary = now.plus(REFRESH_MARGIN);
        return grant.expiresAt().isAfter(refreshBoundary);
    }

    /** Verifies exact namespace, subject, permissions, and grantRevision match. */
    private static boolean matchesExactScope(AccessGrant grant, Scope scope) {
        Scope gs = grant.scope();
        return gs.namespace().equals(scope.namespace())
                && gs.subject().equals(scope.subject())
                && gs.grantRevision() == scope.grantRevision()
                && gs.permissions().equals(scope.permissions());
    }

    /** Evicts and closes any cached grants for the same (namespace, subject) from an older grant revision. */
    private void evictStaleRevisions(String namespace, String subject, long currentGrantRevision) {
        for (CacheKey k : cache.keySet()) {
            if (k.namespace.equals(namespace)
                    && k.subject.equals(subject)
                    && k.grantRevision != currentGrantRevision) {
                CachedGrant old = cache.remove(k);
                if (old != null) {
                    old.grant.close();
                }
            }
        }
    }

    /** Computes an immutable SHA-256 fingerprint of {@code profile} including egress policy and timeouts. */
    private static String computeProfileFingerprint(CloudProfile profile) {
        List<String> hosts = new ArrayList<>(profile.egressPolicy().approvedHosts());
        Collections.sort(hosts);
        List<String> regions = new ArrayList<>(profile.egressPolicy().approvedRegions());
        Collections.sort(regions);
        String jcs = AdkChecks.toJcs(List.of(
                profile.project(),
                profile.location(),
                profile.apiVersion(),
                profile.credentialRef(),
                Long.toString(profile.connectTimeout().toMillis()),
                Long.toString(profile.requestTimeout().toMillis()),
                hosts,
                regions,
                profile.egressPolicy().proxyRef().orElse("")));
        return AdkChecks.sha256Utf8(jcs);
    }

    /** Cached owned grant paired with its resolution timestamp. */
    public record CachedGrant(AccessGrant grant, Instant resolvedAt) {}

    /** Single-flight cache key binding exact caller scope and profile fingerprint. */
    private record CacheKey(
            String namespace,
            String subject,
            String credentialRef,
            String profileFingerprint,
            List<String> sortedPermissions,
            long grantRevision,
            Instant deadline) {

        /** Constructs a normalized {@link CacheKey}. */
        static CacheKey of(Scope scope, String credentialRef, String profileFingerprint) {
            List<String> perms = new ArrayList<>(scope.permissions());
            Collections.sort(perms);
            return new CacheKey(
                    scope.namespace(),
                    scope.subject(),
                    credentialRef,
                    profileFingerprint,
                    List.copyOf(perms),
                    scope.grantRevision(),
                    scope.deadline());
        }
    }
}
