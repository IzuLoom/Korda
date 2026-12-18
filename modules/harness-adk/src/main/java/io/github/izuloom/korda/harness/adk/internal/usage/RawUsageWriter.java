package io.github.izuloom.korda.harness.adk.internal.usage;

import com.google.genai.types.GenerateContentResponseUsageMetadata;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.harness.usage.CaptureKind;
import io.github.izuloom.korda.harness.usage.RawUsageRef;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Scoped, redacted raw usage metadata artifact recorder (UA-1).
 *
 * <p>Stores strictly bounded, redacted {@code usageMetadata} snapshots (never prompts, full
 * responses, credentials, or reasoning text) keyed by opaque object IDs with explicit retention
 * expiry so auditors can inspect raw evidence independently of summary access and expired entries
 * fail closed with {@code GONE}.</p>
 */
public final class RawUsageWriter {
    /** Default raw usage retention duration (24 hours). */
    public static final Duration DEFAULT_RETENTION = Duration.ofHours(24);

    private final Clock clock;
    private final Duration retention;
    private final String apiVersion;
    private final Map<String, StoredRaw> store = new ConcurrentHashMap<>();

    /** Constructs a raw usage writer bound to {@code apiVersion} and {@code clock}. */
    public RawUsageWriter(String apiVersion, Clock clock) {
        this(apiVersion, clock, DEFAULT_RETENTION);
    }

    /** Constructs a raw usage writer with an explicit retention window. */
    public RawUsageWriter(String apiVersion, Clock clock, Duration retention) {
        this.apiVersion = AdkChecks.requireNonBlank(apiVersion, "apiVersion");
        this.clock = AdkChecks.requireNonNull(clock, "clock");
        this.retention = AdkChecks.requirePositiveDuration(retention, "retention");
    }

    /**
     * Captures a redacted SDK {@link GenerateContentResponseUsageMetadata} snapshot as an
     * {@link CaptureKind#SDK_SNAPSHOT} artifact.
     */
    public RawUsageRef writeSdkSnapshot(
            GenerateContentResponseUsageMetadata metadata, String accessPolicy, String captureLayer) {
        AdkChecks.requireNonNull(metadata, "metadata");
        AdkChecks.requireNonBlank(accessPolicy, "accessPolicy");
        AdkChecks.requireNonBlank(captureLayer, "captureLayer");
        byte[] jsonBytes = metadata.toJson().getBytes(StandardCharsets.UTF_8);
        return writeBytes(jsonBytes, CaptureKind.SDK_SNAPSHOT, accessPolicy, captureLayer);
    }

    /**
     * Captures a strictly validated raw wire usage subtree as a {@link CaptureKind#WIRE_USAGE}
     * artifact.
     */
    public RawUsageRef writeWireUsage(byte[] validatedWireJson, String accessPolicy, String captureLayer) {
        AdkChecks.requireNonNull(validatedWireJson, "validatedWireJson");
        AdkChecks.requireNonBlank(accessPolicy, "accessPolicy");
        AdkChecks.requireNonBlank(captureLayer, "captureLayer");
        if (validatedWireJson.length == 0 || validatedWireJson.length > StrictUsageDecoder.MAX_BYTES) {
            throw new IllegalArgumentException("Raw usage payload outside 1..65536 bytes");
        }
        return writeBytes(validatedWireJson.clone(), CaptureKind.WIRE_USAGE, accessPolicy, captureLayer);
    }

    /** Reads raw snapshot bytes if present and unexpired, or empty if absent/expired. */
    public Optional<byte[]> readIfLive(String objectId) {
        StoredRaw entry = store.get(objectId);
        if (entry == null || !entry.expiresAt.isAfter(clock.instant())) {
            return Optional.empty();
        }
        return Optional.of(entry.bytes.clone());
    }

    /** Returns {@code true} if {@code objectId} existed and has now expired (for {@code GONE}). */
    public boolean isExpired(String objectId) {
        StoredRaw entry = store.get(objectId);
        return entry != null && !entry.expiresAt.isAfter(clock.instant());
    }

    /** Persists bounded bytes and issues a {@link RawUsageRef}. */
    private RawUsageRef writeBytes(
            byte[] bytes, CaptureKind kind, String accessPolicy, String captureLayer) {
        String objectId = "raw_" + AdkChecks.randomBase64Url(16);
        String sha = AdkChecks.sha256Hex(bytes);
        Instant expiresAt = clock.instant().plus(retention);
        store.put(objectId, new StoredRaw(bytes, expiresAt));
        return new RawUsageRef(
                "com.google.genai:google-genai",
                "2.7.0",
                apiVersion,
                captureLayer,
                kind,
                objectId,
                sha,
                accessPolicy,
                expiresAt);
    }

    /** In-memory stored raw usage entry. */
    private record StoredRaw(byte[] bytes, Instant expiresAt) {}
}
