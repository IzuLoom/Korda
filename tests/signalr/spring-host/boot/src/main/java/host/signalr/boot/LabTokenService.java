package host.signalr.boot;

import io.github.izuloom.korda.signalr.HubIdentity;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Ephemeral HMAC-SHA256 token authority matching {@code ReferenceHost/LabTokenAuth.cs}.
 * Issues and verifies {@code payloadB64.sigB64} tokens for {@code userA}/{@code userB}/{@code userC}
 * across {@code tenant1}/{@code tenant2} with revocation tracking and zero token logging.
 */
public final class LabTokenService {
    /** Fixed lab issuer identifier stored on authenticated {@link HubIdentity} instances. */
    public static final String ISSUER = "korda-lab-issuer";
    /** Maximum Unix epoch second supported by .NET DateTimeOffset minus safety margin. */
    private static final long MAX_UNIX_SECONDS = 253_402_300_739L;
    /** Allowed fixture subjects. */
    private static final Set<String> SUBJECTS = Set.of("userA", "userB", "userC");
    /** Allowed fixture tenants. */
    private static final Set<String> TENANTS = Set.of("tenant1", "tenant2");

    /** Cloned HMAC-SHA256 signing key. */
    private final byte[] key;
    /** Revoked token IDs. */
    private final Set<String> revokedTokenIds = ConcurrentHashMap.newKeySet();
    /** Revoked tenant-qualified subjects ({@code tenant:sub}). */
    private final Set<String> revokedSubjects = ConcurrentHashMap.newKeySet();

    /**
     * Decoded payload of a signed lab bearer token.
     *
     * @param sub subject name
     * @param tenant tenant name
     * @param scopes granted scope names
     * @param expUnixSeconds optional expiration epoch second
     * @param tokenId unique token identifier
     */
    public record TokenPayload(
        String sub,
        String tenant,
        List<String> scopes,
        Long expUnixSeconds,
        String tokenId
    ) {
        /**
         * Creates an immutable defensive copy of token scopes.
         *
         * @param sub subject name
         * @param tenant tenant name
         * @param scopes scope list
         * @param expUnixSeconds optional expiration epoch second
         * @param tokenId token identifier
         */
        public TokenPayload {
            scopes = scopes == null ? List.of() : List.copyOf(scopes);
        }
    }

    /**
     * Pair of minted raw token string and its structured payload.
     *
     * @param token signed {@code payloadB64.sigB64} token
     * @param payload structured payload
     */
    public record MintedToken(String token, TokenPayload payload) {}

    /**
     * Creates a lab token authority backed by the supplied HMAC secret key.
     *
     * @param secretKey HMAC key bytes (at least 16 bytes)
     */
    public LabTokenService(byte[] secretKey) {
        if (secretKey == null || secretKey.length < 16) {
            throw new IllegalArgumentException("Auth secret key must be at least 16 bytes");
        }
        this.key = secretKey.clone();
    }

    /**
     * Reports whether a subject name is one of the allowed fixture identities.
     *
     * @param subject candidate subject string
     * @return true for {@code userA}, {@code userB}, or {@code userC}
     */
    public static boolean isSubject(String subject) {
        return subject != null && SUBJECTS.contains(subject);
    }

    /**
     * Reports whether a tenant name is one of the allowed fixture tenants.
     *
     * @param tenant candidate tenant string
     * @return true for {@code tenant1} or {@code tenant2}
     */
    public static boolean isTenant(String tenant) {
        return tenant != null && TENANTS.contains(tenant);
    }

    /**
     * Builds the canonical tenant-qualified routing key matching {@code LabTokenService.OwnerKey}.
     *
     * @param tenant tenant identifier
     * @param destination subject or group identifier
     * @return {@code tenant:destination}
     */
    public static String ownerKey(String tenant, String destination) {
        return tenant + ":" + destination;
    }

    /**
     * Mints a signed lab bearer token. Relative lifetimes retain the fractional part of the
     * issuance time so that a delayed poll cannot roll back a later refresh in the same second.
     * Explicit Unix deadlines retain the reference host's whole-second precision.
     *
     * @param sub fixture subject
     * @param tenant fixture tenant
     * @param scopes granted scopes
     * @param lifetimeSeconds optional relative lifetime in seconds
     * @param explicitExpUnixSeconds optional explicit Unix expiration second
     * @param tokenId optional explicit token ID
     * @return signed token and decoded payload
     */
    public MintedToken mint(
            String sub,
            String tenant,
            List<String> scopes,
            Long lifetimeSeconds,
            Long explicitExpUnixSeconds,
            String tokenId) {
        String effectiveSub = (sub == null || sub.isBlank()) ? "userA" : sub;
        String effectiveTenant = (tenant == null || tenant.isBlank()) ? "tenant1" : tenant;
        if (!isSubject(effectiveSub) || !isTenant(effectiveTenant)) {
            throw new IllegalArgumentException("invalid_fixture_identity");
        }
        Long exp = explicitExpUnixSeconds;
        int expiryNanos = 0;
        if (exp == null && lifetimeSeconds != null) {
            Instant issued = Instant.now();
            long candidate;
            try {
                candidate = Math.addExact(issued.getEpochSecond(), lifetimeSeconds);
            } catch (ArithmeticException overflow) {
                candidate = lifetimeSeconds > 0 ? MAX_UNIX_SECONDS : Long.MIN_VALUE;
            }
            exp = Math.min(candidate, MAX_UNIX_SECONDS);
            if (candidate < MAX_UNIX_SECONDS) {
                expiryNanos = issued.getNano();
            }
        }
        String effectiveId = (tokenId == null || tokenId.isBlank())
            ? UUID.randomUUID().toString().replace("-", "") : tokenId;
        List<String> effectiveScopes = scopes == null ? List.of() : List.copyOf(scopes);
        TokenPayload payload = new TokenPayload(effectiveSub, effectiveTenant, effectiveScopes, exp, effectiveId);

        Map<String, Object> jsonObj = new LinkedHashMap<>();
        jsonObj.put("sub", payload.sub());
        jsonObj.put("tenant", payload.tenant());
        jsonObj.put("scopes", payload.scopes());
        jsonObj.put("expUnixSeconds", payload.expUnixSeconds());
        if (expiryNanos != 0) {
            jsonObj.put("expNanos", expiryNanos);
        }
        jsonObj.put("tokenId", payload.tokenId());
        byte[] jsonBytes = HostJson.stringify(jsonObj).getBytes(StandardCharsets.UTF_8);
        String payloadB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(jsonBytes);
        byte[] sig = hmacSha256(payloadB64.getBytes(StandardCharsets.US_ASCII));
        String sigB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(sig);
        return new MintedToken(payloadB64 + "." + sigB64, payload);
    }

    /**
     * Marks a specific token identifier as revoked.
     *
     * @param tokenId token identifier
     */
    public void revokeToken(String tokenId) {
        if (tokenId != null && !tokenId.isBlank()) {
            revokedTokenIds.add(tokenId);
        }
    }

    /**
     * Marks all tokens for a tenant-qualified subject as revoked.
     *
     * @param sub subject identifier
     * @param tenant tenant identifier
     */
    public void revokeSubject(String sub, String tenant) {
        if (sub != null && !sub.isBlank()) {
            String effectiveTenant = (tenant == null || tenant.isBlank()) ? "tenant1" : tenant;
            revokedSubjects.add(ownerKey(effectiveTenant, sub));
        }
    }

    /** Clears all active token and subject revocations. */
    public void clearRevocations() {
        revokedTokenIds.clear();
        revokedSubjects.clear();
    }

    /**
     * Validates a raw token string and converts it into an immutable authenticated {@link HubIdentity}.
     *
     * @param rawToken raw bearer or query token
     * @return verified {@link HubIdentity}, or empty if malformed, invalid, revoked, or expired
     */
    public Optional<HubIdentity> validate(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return Optional.empty();
        }
        int dot = rawToken.indexOf('.');
        if (dot <= 0 || dot == rawToken.length() - 1 || rawToken.indexOf('.', dot + 1) >= 0) {
            return Optional.empty();
        }
        String payloadB64 = rawToken.substring(0, dot);
        String sigB64 = rawToken.substring(dot + 1);
        byte[] providedSig;
        byte[] payloadBytes;
        try {
            providedSig = Base64.getUrlDecoder().decode(sigB64);
            payloadBytes = Base64.getUrlDecoder().decode(payloadB64);
        } catch (IllegalArgumentException badBase64) {
            return Optional.empty();
        }
        byte[] expectedSig = hmacSha256(payloadB64.getBytes(StandardCharsets.US_ASCII));
        if (!MessageDigest.isEqual(expectedSig, providedSig)) {
            return Optional.empty();
        }
        Map<String, Object> obj;
        try {
            obj = HostJson.parseObject(new String(payloadBytes, StandardCharsets.UTF_8));
        } catch (RuntimeException badJson) {
            return Optional.empty();
        }
        if (!(obj.get("sub") instanceof String sub)
                || !(obj.get("tenant") instanceof String tenant)
                || !(obj.get("tokenId") instanceof String tokenId)) {
            return Optional.empty();
        }
        if (!isSubject(sub) || !isTenant(tenant) || tokenId.isBlank()) {
            return Optional.empty();
        }
        if (revokedTokenIds.contains(tokenId) || revokedSubjects.contains(ownerKey(tenant, sub))) {
            return Optional.empty();
        }
        Optional<Instant> expiresAt = Optional.empty();
        Object rawExp = obj.get("expUnixSeconds");
        if (rawExp != null) {
            if (!(rawExp instanceof Long expSec)) {
                return Optional.empty();
            }
            if (!(obj.getOrDefault("expNanos", 0L) instanceof Long nanos)
                    || nanos < 0 || nanos >= 1_000_000_000L
                    || expSec < Instant.MIN.getEpochSecond() || expSec > MAX_UNIX_SECONDS) {
                return Optional.empty();
            }
            Instant deadline = Instant.ofEpochSecond(expSec, nanos);
            if (!deadline.isAfter(Instant.now())) {
                return Optional.empty();
            }
            expiresAt = Optional.of(deadline);
        }
        List<String> scopes = new ArrayList<>();
        Object rawScopes = obj.get("scopes");
        if (rawScopes instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String s && !s.isBlank()) {
                    scopes.add(s);
                }
            }
        }
        Map<String, List<String>> claims = new LinkedHashMap<>();
        claims.put("tenant", List.of(tenant));
        claims.put("jti", List.of(tokenId));
        if (!scopes.isEmpty()) {
            claims.put("scope", List.copyOf(scopes));
        }
        return Optional.of(new HubIdentity(
            true,
            ISSUER,
            tenant,
            sub,
            Optional.of(ownerKey(tenant, sub)),
            claims,
            expiresAt
        ));
    }

    /**
     * Computes HMAC-SHA256 over the supplied ASCII bytes.
     *
     * @param input data bytes
     * @return 32-byte MAC
     */
    private byte[] hmacSha256(byte[] input) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(input);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
        }
    }
}
