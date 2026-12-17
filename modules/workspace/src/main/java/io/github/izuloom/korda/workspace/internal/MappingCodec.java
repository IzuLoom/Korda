package io.github.izuloom.korda.workspace.internal;

import io.github.izuloom.korda.workspace.Access;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.Grant;
import io.github.izuloom.korda.workspace.LeaseId;
import io.github.izuloom.korda.workspace.ReleaseResult;
import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import io.github.izuloom.korda.workspace.WorkspaceRequest;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Deterministic big-endian binary codec and SHA-256 framing engine for workspace slots, requests,
 * mappings, renewals, replay keys, file headers, journal frames, and slot snapshots.
 */
public final class MappingCodec {
    /** Four-byte ASCII magic prefix for the slot registry log ({@code KWR1}). */
    public static final byte[] REGISTRY_MAGIC = {'K', 'W', 'R', '1'};

    /** Four-byte ASCII magic prefix for per-slot journal logs ({@code KWS1}). */
    public static final byte[] SLOT_MAGIC = {'K', 'W', 'S', '1'};

    /** Maximum allowed encoded frame length after the 4-byte length prefix (1 MiB). */
    public static final int MAX_FRAME_BYTES = 1_048_576;

    /** Minimum valid frame length after the 4-byte prefix (seq 8 + prior 32 + tag 1 + trailer 32). */
    public static final int MIN_FRAME_BYTES = 73;

    /** Maximum allowed persisted request object size (2 MiB). */
    public static final int MAX_REQUEST_BYTES = 2 * 1_048_576;

    /** Maximum allowed identity string length in UTF-8 bytes. */
    public static final int MAX_IDENTITY_BYTES = 256;

    /** Maximum replay entries retained per slot snapshot. */
    public static final int MAX_REPLAY_ENTRIES = 4096;

    /** Maximum release entries retained per slot snapshot. */
    public static final int MAX_RELEASE_ENTRIES = 512;

    /** Registry tag for registering a slot once. */
    public static final int TAG_REGISTER = 1;

    /** Registry tag for advancing a slot's generation watermark and request digest. */
    public static final int TAG_ADVANCE = 2;

    /** Slot tag for initial generation reservation prior to directory creation. */
    public static final int TAG_PREPARING = 16;

    /** Slot tag for incremental job and area directory creation. */
    public static final int TAG_MAKING = 17;

    /** Slot tag for an active lease snapshot. */
    public static final int TAG_ACTIVE = 18;

    /** Slot tag for an in-progress revocation prior to cleanup completion. */
    public static final int TAG_REVOKING = 19;

    /** Slot tag for an unresolved or explicitly quarantined cleanup state. */
    public static final int TAG_CLEANUP_PENDING = 20;

    /** Slot tag for a verified terminal release retaining watermark and tombstones. */
    public static final int TAG_RELEASED = 21;

    /** Release entry disposition code for {@link ReleaseResult#CLEANUP_PENDING}. */
    public static final int DISPOSITION_CLEANUP_PENDING = 1;

    /** Release entry disposition code for {@link ReleaseResult#RELEASED}. */
    public static final int DISPOSITION_RELEASED = 2;

    /** Relative sibling directory names in {@link Area} declaration order. */
    public static final List<String> AREA_SIBLING_NAMES = List.of(
            "work", "home", "tmp", "cache", "logs", "artifacts");

    /** 32 zero bytes used as the prior hash of sequence-1 frames. */
    public static final byte[] ZERO_HASH = new byte[32];

    private static final HexFormat HEX = HexFormat.of();

    /** Prevents instantiation of this stateless codec utility. */
    private MappingCodec() {}

    /**
     * Returns the fixed sibling directory name for {@code area}.
     *
     * @param area workspace area enum constant
     * @return relative directory name ({@code work}, {@code home}, {@code tmp}, {@code cache}, {@code logs}, or {@code artifacts})
     */
    public static String areaDirectoryName(Area area) {
        Objects.requireNonNull(area, "area");
        return AREA_SIBLING_NAMES.get(area.ordinal());
    }

    /**
     * Computes raw 32-byte SHA-256 of {@code data}.
     *
     * @param data raw input bytes
     * @return 32-byte SHA-256 digest
     */
    public static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /**
     * Formats raw digest bytes as lowercase hexadecimal text.
     *
     * @param bytes raw bytes
     * @return lowercase hex string
     */
    public static String toHex(byte[] bytes) {
        return HEX.formatHex(bytes);
    }

    /**
     * Parses a validated 64-character lowercase hex digest into 32 raw bytes.
     *
     * @param hex 64 lowercase hex characters
     * @return 32 raw bytes
     */
    public static byte[] fromHex64(String hex) {
        SegmentRules.requireHex64(hex, "digest");
        return HEX.parseHex(hex);
    }

    /**
     * Encodes the WS-A slot preimage: four consecutive framed strings without domain or count.
     *
     * @param target concrete target tuple
     * @param workspaceId workspace identifier
     * @return encoded slot preimage bytes
     */
    public static byte[] encodeSlotPreimage(TargetRef target, String workspaceId) {
        Objects.requireNonNull(target, "target");
        SegmentRules.requireId(workspaceId, "workspaceId");
        Writer out = new Writer();
        out.writeTarget(target);
        out.writeString(workspaceId);
        return out.toByteArray();
    }

    /**
     * Computes the 32-byte SHA-256 slot digest for {@code target} and {@code workspaceId}.
     *
     * @param target concrete target tuple
     * @param workspaceId workspace identifier
     * @return 32-byte slot digest
     */
    public static byte[] slotDigest(TargetRef target, String workspaceId) {
        return sha256(encodeSlotPreimage(target, workspaceId));
    }

    /**
     * Encodes one {@link FileRef} as flattened target/workspace/generation, framed area name, and
     * framed segment list.
     *
     * @param fileRef validated file reference
     * @return canonical encoded bytes
     */
    public static byte[] encodeFileRef(FileRef fileRef) {
        Objects.requireNonNull(fileRef, "fileRef");
        Writer out = new Writer();
        out.writeWorkspaceRef(fileRef.workspace());
        out.writeString(fileRef.area().name());
        out.writeU32(fileRef.segments().size());
        for (String seg : fileRef.segments()) {
            out.writeString(seg);
        }
        return out.toByteArray();
    }

    /**
     * Encodes a {@link WorkspaceRequest} canonically with leading framed {@code workspace/request/1},
     * grants sorted by unsigned encoded subtree bytes, and rights sorted lexically.
     *
     * @param request validated workspace request
     * @return canonical WS-A request bytes
     */
    public static byte[] encodeRequest(WorkspaceRequest request) {
        Objects.requireNonNull(request, "request");
        List<EncodedGrant> encodedGrants = new ArrayList<>(request.grants().size());
        for (Grant grant : request.grants()) {
            byte[] subtreeBytes = encodeFileRef(grant.subtree());
            List<String> sortedRights = grant.rights().stream()
                    .map(Enum::name)
                    .sorted()
                    .toList();
            encodedGrants.add(new EncodedGrant(subtreeBytes, sortedRights));
        }
        encodedGrants.sort((a, b) -> Arrays.compareUnsigned(a.subtreeBytes, b.subtreeBytes));

        Writer out = new Writer();
        out.writeString("workspace/request/1");
        out.writeWorkspaceRef(request.ref());
        out.writeU32(encodedGrants.size());
        for (EncodedGrant eg : encodedGrants) {
            out.writeRaw(eg.subtreeBytes);
            out.writeU32(eg.sortedRights.size());
            for (String right : eg.sortedRights) {
                out.writeString(right);
            }
        }
        out.writeI64(request.ttl().toMillis());
        out.writeI64(request.quotaBytes());
        out.writeString(request.policyDigest());
        return out.toByteArray();
    }

    /**
     * Decodes canonical WS-A request bytes, rejecting truncation, trailing bytes, non-canonical
     * ordering, oversized payloads, or invalid record components.
     *
     * @param bytes persisted canonical request bytes
     * @return reconstructed validated {@link WorkspaceRequest}
     * @throws IllegalArgumentException if the bytes do not represent a canonical valid request
     */
    public static WorkspaceRequest decodeRequest(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length == 0 || bytes.length > MAX_REQUEST_BYTES) {
            throw new IllegalArgumentException("request object size out of bounds");
        }
        Reader in = new Reader(bytes);
        String domain = in.readString(64);
        if (!"workspace/request/1".equals(domain)) {
            throw new IllegalArgumentException("unexpected request domain");
        }
        WorkspaceRef ref = in.readWorkspaceRef();
        int grantCount = in.readU32Bounded(1, SegmentRules.MAX_GRANTS);
        List<Grant> grants = new ArrayList<>(grantCount);
        byte[] prevSubtree = null;
        for (int i = 0; i < grantCount; i++) {
            int start = in.position();
            FileRef subtree = in.readFileRef();
            byte[] subtreeBytes = Arrays.copyOfRange(bytes, start, in.position());
            if (prevSubtree != null && Arrays.compareUnsigned(prevSubtree, subtreeBytes) >= 0) {
                throw new IllegalArgumentException("grants are not strictly sorted by subtree bytes");
            }
            prevSubtree = subtreeBytes;
            int rightCount = in.readU32Bounded(1, Access.values().length);
            EnumSet<Access> rights = EnumSet.noneOf(Access.class);
            String prevRight = null;
            for (int r = 0; r < rightCount; r++) {
                String rightName = in.readString(32);
                if (prevRight != null && prevRight.compareTo(rightName) >= 0) {
                    throw new IllegalArgumentException("grant rights are not strictly sorted lexically");
                }
                prevRight = rightName;
                Access access;
                try {
                    access = Access.valueOf(rightName);
                } catch (IllegalArgumentException ex) {
                    throw new IllegalArgumentException("unknown access right");
                }
                rights.add(access);
            }
            grants.add(new Grant(subtree, rights));
        }
        long ttlMillis = in.readI64();
        if (ttlMillis < SegmentRules.MIN_TTL_MILLIS || ttlMillis > SegmentRules.MAX_TTL_MILLIS) {
            throw new IllegalArgumentException("decoded ttl out of range");
        }
        long quotaBytes = in.readI64();
        String policyDigest = in.readString(64);
        in.requireEof();
        return new WorkspaceRequest(ref, grants, Duration.ofMillis(ttlMillis), quotaBytes, policyDigest);
    }

    /**
     * Encodes the WS-A mapping preimage with leading framed {@code workspace/map/1}, framed
     * request digest hex, base and job identities, and the six area triples directly without count.
     *
     * @param requestDigestHex 64-character lowercase hex request digest
     * @param baseIdentity validated base root identity
     * @param jobIdentity validated generation job root identity
     * @param areaIdentities six area identities in {@link Area} declaration order
     * @return canonical WS-A mapping preimage bytes
     */
    public static byte[] encodeMappingPreimage(
            String requestDigestHex,
            String baseIdentity,
            String jobIdentity,
            List<String> areaIdentities) {
        SegmentRules.requireHex64(requestDigestHex, "requestDigestHex");
        validateIdentity(baseIdentity);
        validateIdentity(jobIdentity);
        Objects.requireNonNull(areaIdentities, "areaIdentities");
        if (areaIdentities.size() != Area.values().length) {
            throw new IllegalArgumentException("areaIdentities must have 6 entries");
        }
        Writer out = new Writer();
        out.writeString("workspace/map/1");
        out.writeString(requestDigestHex);
        out.writeString(baseIdentity);
        out.writeString(jobIdentity);
        Area[] areas = Area.values();
        for (int i = 0; i < areas.length; i++) {
            String areaId = areaIdentities.get(i);
            validateIdentity(areaId);
            out.writeString(areas[i].name());
            out.writeString(AREA_SIBLING_NAMES.get(i));
            out.writeString(areaId);
        }
        return out.toByteArray();
    }

    /**
     * Computes the lowercase hex SHA-256 mapping digest for a completed generation root set.
     *
     * @param requestDigestHex 64-character lowercase hex request digest
     * @param baseIdentity validated base root identity
     * @param jobIdentity validated generation job root identity
     * @param areaIdentities six area identities in {@link Area} declaration order
     * @return 64-character lowercase hex mapping digest
     */
    public static String mappingDigestHex(
            String requestDigestHex,
            String baseIdentity,
            String jobIdentity,
            List<String> areaIdentities) {
        return toHex(sha256(encodeMappingPreimage(requestDigestHex, baseIdentity, jobIdentity, areaIdentities)));
    }

    /**
     * Encodes the WS-G renewal operation preimage: framed {@code workspace/renew/1}, framed lease
     * ID, and signed 64-bit TTL milliseconds.
     *
     * @param leaseId active lease identifier
     * @param ttl validated whole-millisecond TTL
     * @return encoded renewal operation bytes
     */
    public static byte[] encodeRenewPreimage(LeaseId leaseId, Duration ttl) {
        Objects.requireNonNull(leaseId, "leaseId");
        SegmentRules.requireTtl(ttl);
        Writer out = new Writer();
        out.writeString("workspace/renew/1");
        out.writeString(leaseId.value());
        out.writeI64(ttl.toMillis());
        return out.toByteArray();
    }

    /**
     * Encodes the WS-L replay key preimage: framed {@code workspace/key/1}, subject, target tuple,
     * idempotency key, and operation name ({@code acquire} or {@code renew}).
     *
     * @param subject validated caller subject
     * @param target concrete target tuple
     * @param idempotencyKey validated replay key
     * @param operation operation name ({@code "acquire"} or {@code "renew"})
     * @return encoded replay key preimage bytes
     */
    public static byte[] encodeReplayKeyPreimage(
            String subject,
            TargetRef target,
            String idempotencyKey,
            String operation) {
        SegmentRules.requireOpaqueToken(subject, "subject");
        Objects.requireNonNull(target, "target");
        SegmentRules.requireOpaqueToken(idempotencyKey, "idempotencyKey");
        if (!"acquire".equals(operation) && !"renew".equals(operation)) {
            throw new IllegalArgumentException("unsupported replay operation");
        }
        Writer out = new Writer();
        out.writeString("workspace/key/1");
        out.writeString(subject);
        out.writeTarget(target);
        out.writeString(idempotencyKey);
        out.writeString(operation);
        return out.toByteArray();
    }

    /**
     * Encodes the registry log file header ({@code KWR1} + base identity + target).
     *
     * @param baseIdentity validated base root identity
     * @param target host target tuple
     * @return encoded header bytes
     */
    public static byte[] encodeRegistryHeader(String baseIdentity, TargetRef target) {
        validateIdentity(baseIdentity);
        Objects.requireNonNull(target, "target");
        Writer out = new Writer();
        out.writeRaw(REGISTRY_MAGIC);
        out.writeString(baseIdentity);
        out.writeTarget(target);
        return out.toByteArray();
    }

    /**
     * Encodes a slot log file header ({@code KWS1} + base identity + target + raw 32-byte slot digest).
     *
     * @param baseIdentity validated base root identity
     * @param target host target tuple
     * @param slotDigest 32-byte slot digest
     * @return encoded header bytes
     */
    public static byte[] encodeSlotHeader(String baseIdentity, TargetRef target, byte[] slotDigest) {
        validateIdentity(baseIdentity);
        Objects.requireNonNull(target, "target");
        requireBytes32(slotDigest, "slotDigest");
        Writer out = new Writer();
        out.writeRaw(SLOT_MAGIC);
        out.writeString(baseIdentity);
        out.writeTarget(target);
        out.writeRaw(slotDigest);
        return out.toByteArray();
    }

    /**
     * Encodes one complete append-only journal frame (u32 length, i64 seq, raw32 prior hash,
     * u8 tag, payload, raw32 trailer SHA-256).
     *
     * @param sequence positive frame sequence number
     * @param priorFullHash 32-byte prior full-frame SHA-256 (32 zero bytes for sequence 1)
     * @param tag unsigned 8-bit frame tag
     * @param payload frame body payload
     * @return complete framed bytes ready to append
     */
    public static byte[] encodeFrame(long sequence, byte[] priorFullHash, int tag, byte[] payload) {
        if (sequence <= 0L) {
            throw new IllegalArgumentException("frame sequence must be positive");
        }
        requireBytes32(priorFullHash, "priorFullHash");
        if (sequence == 1L && !Arrays.equals(priorFullHash, ZERO_HASH)) {
            throw new IllegalArgumentException("sequence 1 must use 32 zero bytes as prior hash");
        }
        if (tag < 0 || tag > 255) {
            throw new IllegalArgumentException("frame tag out of u8 range");
        }
        Objects.requireNonNull(payload, "payload");
        long bodyAndTrailerLen = 8L + 32L + 1L + payload.length + 32L;
        if (bodyAndTrailerLen > MAX_FRAME_BYTES) {
            throw new IllegalArgumentException("frame exceeds 1 MiB limit");
        }
        Writer body = new Writer();
        body.writeI64(sequence);
        body.writeRaw(priorFullHash);
        body.writeU8(tag);
        body.writeRaw(payload);
        byte[] bodyBytes = body.toByteArray();
        byte[] trailer = sha256(bodyBytes);

        Writer frame = new Writer();
        frame.writeU32((int) bodyAndTrailerLen);
        frame.writeRaw(bodyBytes);
        frame.writeRaw(trailer);
        return frame.toByteArray();
    }

    /**
     * Encodes a registry TAG_REGISTER (1) payload containing the raw 32-byte slot digest.
     *
     * @param slotDigest 32-byte slot digest
     * @return 32-byte payload
     */
    public static byte[] encodeRegistryRegisterPayload(byte[] slotDigest) {
        requireBytes32(slotDigest, "slotDigest");
        return slotDigest.clone();
    }

    /**
     * Encodes a registry TAG_ADVANCE (2) payload containing slot digest, generation, and request digest.
     *
     * @param slotDigest 32-byte slot digest
     * @param generation strictly positive generation watermark
     * @param requestDigest 32-byte request digest
     * @return 72-byte payload
     */
    public static byte[] encodeRegistryAdvancePayload(byte[] slotDigest, long generation, byte[] requestDigest) {
        requireBytes32(slotDigest, "slotDigest");
        if (generation <= 0L) {
            throw new IllegalArgumentException("generation must be positive");
        }
        requireBytes32(requestDigest, "requestDigest");
        Writer out = new Writer();
        out.writeRaw(slotDigest);
        out.writeI64(generation);
        out.writeRaw(requestDigest);
        return out.toByteArray();
    }

    /**
     * Encodes a complete slot snapshot payload for tags 16 through 21.
     *
     * @param snapshot snapshot to serialize
     * @return canonical snapshot payload bytes
     */
    public static byte[] encodeSlotSnapshot(RecoveredState.SlotSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        requireBytes32(snapshot.requestDigest(), "requestDigest");
        if (snapshot.generationWatermark() <= 0L) {
            throw new IllegalArgumentException("generationWatermark must be positive");
        }
        SegmentRules.requireHex64(snapshot.leaseId(), "leaseId");
        SegmentRules.requireOpaqueToken(snapshot.subject(), "subject");
        if (snapshot.identities().size() > 7) {
            throw new IllegalArgumentException("identities count exceeds 7");
        }
        if (snapshot.chargedBytes() < 0L) {
            throw new IllegalArgumentException("chargedBytes must be nonnegative");
        }
        if (snapshot.replayEntries().size() > MAX_REPLAY_ENTRIES) {
            throw new IllegalArgumentException("replay entries exceed limit");
        }
        if (snapshot.releaseEntries().size() > MAX_RELEASE_ENTRIES) {
            throw new IllegalArgumentException("release entries exceed limit");
        }

        List<RecoveredState.ReplayEntry> sortedReplays = new ArrayList<>(snapshot.replayEntries());
        sortedReplays.sort((a, b) -> Arrays.compareUnsigned(a.keyDigest(), b.keyDigest()));
        for (int i = 1; i < sortedReplays.size(); i++) {
            if (Arrays.compareUnsigned(sortedReplays.get(i - 1).keyDigest(), sortedReplays.get(i).keyDigest()) >= 0) {
                throw new IllegalArgumentException("duplicate replay key digest");
            }
        }

        List<RecoveredState.ReleaseEntry> sortedReleases = new ArrayList<>(snapshot.releaseEntries());
        sortedReleases.sort(Comparator.comparing(
                e -> e.leaseId().getBytes(StandardCharsets.UTF_8),
                Arrays::compareUnsigned));
        for (int i = 1; i < sortedReleases.size(); i++) {
            if (sortedReleases.get(i - 1).leaseId().equals(sortedReleases.get(i).leaseId())) {
                throw new IllegalArgumentException("duplicate release leaseId");
            }
        }

        Writer out = new Writer();
        out.writeRaw(snapshot.requestDigest());
        out.writeI64(snapshot.generationWatermark());
        out.writeString(snapshot.leaseId());
        out.writeString(snapshot.subject());
        out.writeI64(snapshot.effectiveExpiryMillis());
        out.writeU8(snapshot.explicitQuarantine() ? 1 : 0);
        out.writeU32(snapshot.identities().size());
        for (String id : snapshot.identities()) {
            validateIdentity(id);
            out.writeString(id);
        }
        if (snapshot.mappingDigest() == null) {
            out.writeU8(0);
        } else {
            SegmentRules.requireHex64(snapshot.mappingDigest(), "mappingDigest");
            out.writeU8(1);
            out.writeString(snapshot.mappingDigest());
        }
        out.writeI64(snapshot.chargedBytes());
        out.writeU32(sortedReplays.size());
        for (RecoveredState.ReplayEntry entry : sortedReplays) {
            requireBytes32(entry.keyDigest(), "keyDigest");
            requireBytes32(entry.opDigest(), "opDigest");
            SegmentRules.requireHex64(entry.leaseId(), "entry.leaseId");
            out.writeRaw(entry.keyDigest());
            out.writeRaw(entry.opDigest());
            out.writeI64(entry.retainedUntilMillis());
            out.writeString(entry.leaseId());
            out.writeI64(entry.originalExpiryMillis());
        }
        out.writeU32(sortedReleases.size());
        for (RecoveredState.ReleaseEntry entry : sortedReleases) {
            SegmentRules.requireHex64(entry.leaseId(), "release.leaseId");
            requireBytes32(entry.requestDigest(), "release.requestDigest");
            SegmentRules.requireOpaqueToken(entry.subject(), "release.subject");
            out.writeString(entry.leaseId());
            out.writeRaw(entry.requestDigest());
            out.writeString(entry.subject());
            out.writeI64(entry.retainedUntilMillis());
            out.writeU8(entry.disposition() == ReleaseResult.RELEASED
                    ? DISPOSITION_RELEASED
                    : DISPOSITION_CLEANUP_PENDING);
        }
        return out.toByteArray();
    }

    /**
     * Decodes a slot snapshot payload, rejecting malformed lengths, flags, dispositions, extra bytes,
     * or non-canonical entry ordering.
     *
     * @param payload raw snapshot bytes from a verified frame
     * @return decoded immutable {@link RecoveredState.SlotSnapshot}
     */
    public static RecoveredState.SlotSnapshot decodeSlotSnapshot(byte[] payload) {
        Reader in = new Reader(payload);
        byte[] requestDigest = in.readRaw(32);
        long watermark = in.readI64();
        if (watermark <= 0L) {
            throw new IllegalArgumentException("invalid generation watermark");
        }
        String leaseId = SegmentRules.requireHex64(in.readString(64), "leaseId");
        String subject = SegmentRules.requireOpaqueToken(in.readString(SegmentRules.MAX_OPAQUE_UTF8_BYTES), "subject");
        long effectiveExpiry = in.readI64();
        int quarantineFlag = in.readU8();
        if (quarantineFlag != 0 && quarantineFlag != 1) {
            throw new IllegalArgumentException("invalid quarantine flag");
        }
        int idCount = in.readU32Bounded(0, 7);
        List<String> identities = new ArrayList<>(idCount);
        for (int i = 0; i < idCount; i++) {
            String id = in.readString(MAX_IDENTITY_BYTES);
            validateIdentity(id);
            identities.add(id);
        }
        int hasMapping = in.readU8();
        if (hasMapping != 0 && hasMapping != 1) {
            throw new IllegalArgumentException("invalid mapping presence flag");
        }
        String mappingDigest = null;
        if (hasMapping == 1) {
            mappingDigest = SegmentRules.requireHex64(in.readString(64), "mappingDigest");
        }
        long chargedBytes = in.readI64();
        if (chargedBytes < 0L) {
            throw new IllegalArgumentException("negative chargedBytes");
        }
        int replayCount = in.readU32Bounded(0, MAX_REPLAY_ENTRIES);
        List<RecoveredState.ReplayEntry> replays = new ArrayList<>(replayCount);
        byte[] prevKey = null;
        for (int i = 0; i < replayCount; i++) {
            byte[] keyDigest = in.readRaw(32);
            if (prevKey != null && Arrays.compareUnsigned(prevKey, keyDigest) >= 0) {
                throw new IllegalArgumentException("replay entries not canonically sorted");
            }
            prevKey = keyDigest;
            byte[] opDigest = in.readRaw(32);
            long retainedUntil = in.readI64();
            String entryLease = SegmentRules.requireHex64(in.readString(64), "entry.leaseId");
            long originalExpiry = in.readI64();
            replays.add(new RecoveredState.ReplayEntry(
                    keyDigest, opDigest, retainedUntil, entryLease, originalExpiry));
        }
        int releaseCount = in.readU32Bounded(0, MAX_RELEASE_ENTRIES);
        List<RecoveredState.ReleaseEntry> releases = new ArrayList<>(releaseCount);
        byte[] prevLeaseBytes = null;
        for (int i = 0; i < releaseCount; i++) {
            String relLease = SegmentRules.requireHex64(in.readString(64), "release.leaseId");
            byte[] relLeaseBytes = relLease.getBytes(StandardCharsets.UTF_8);
            if (prevLeaseBytes != null && Arrays.compareUnsigned(prevLeaseBytes, relLeaseBytes) >= 0) {
                throw new IllegalArgumentException("release entries not canonically sorted");
            }
            prevLeaseBytes = relLeaseBytes;
            byte[] relReqDigest = in.readRaw(32);
            String relSubject = SegmentRules.requireOpaqueToken(
                    in.readString(SegmentRules.MAX_OPAQUE_UTF8_BYTES), "release.subject");
            long retainedUntil = in.readI64();
            int disp = in.readU8();
            ReleaseResult result;
            if (disp == DISPOSITION_CLEANUP_PENDING) {
                result = ReleaseResult.CLEANUP_PENDING;
            } else if (disp == DISPOSITION_RELEASED) {
                result = ReleaseResult.RELEASED;
            } else {
                throw new IllegalArgumentException("invalid release disposition");
            }
            releases.add(new RecoveredState.ReleaseEntry(
                    relLease, relReqDigest, relSubject, retainedUntil, result));
        }
        in.requireEof();
        return new RecoveredState.SlotSnapshot(
                requestDigest,
                watermark,
                leaseId,
                subject,
                effectiveExpiry,
                quarantineFlag == 1,
                List.copyOf(identities),
                mappingDigest,
                chargedBytes,
                List.copyOf(replays),
                List.copyOf(releases));
    }

    /**
     * Parses a stream of frames starting at {@code offset} in {@code fileBytes}, validating lengths,
     * contiguous sequence numbers starting at 1, prior full-frame hashes, and SHA-256 trailers.
     *
     * @param fileBytes full log file bytes
     * @param offset byte offset immediately following the verified file header
     * @return ordered list of verified frames
     */
    public static List<ParsedFrame> readFrames(byte[] fileBytes, int offset) {
        Objects.requireNonNull(fileBytes, "fileBytes");
        if (offset < 0 || offset > fileBytes.length) {
            throw new IllegalArgumentException("invalid frame offset");
        }
        List<ParsedFrame> frames = new ArrayList<>();
        int pos = offset;
        long expectedSeq = 1L;
        byte[] expectedPrior = ZERO_HASH;

        while (pos < fileBytes.length) {
            if (fileBytes.length - pos < 4) {
                throw new IllegalArgumentException("truncated frame length prefix");
            }
            int bodyAndTrailerLen = readIntBE(fileBytes, pos);
            if (bodyAndTrailerLen < MIN_FRAME_BYTES || bodyAndTrailerLen > MAX_FRAME_BYTES) {
                throw new IllegalArgumentException("frame length out of valid range");
            }
            if (fileBytes.length - pos - 4 < bodyAndTrailerLen) {
                throw new IllegalArgumentException("truncated frame body");
            }
            int bodyStart = pos + 4;
            int bodyLen = bodyAndTrailerLen - 32;
            int trailerStart = bodyStart + bodyLen;

            byte[] bodyBytes = Arrays.copyOfRange(fileBytes, bodyStart, trailerStart);
            byte[] actualTrailer = Arrays.copyOfRange(fileBytes, trailerStart, trailerStart + 32);
            byte[] expectedTrailer = sha256(bodyBytes);
            if (!Arrays.equals(expectedTrailer, actualTrailer)) {
                throw new IllegalArgumentException("frame trailer digest mismatch");
            }

            long seq = readLongBE(bodyBytes, 0);
            if (seq != expectedSeq) {
                throw new IllegalArgumentException("frame sequence gap or mismatch");
            }
            byte[] prior = Arrays.copyOfRange(bodyBytes, 8, 40);
            if (!Arrays.equals(expectedPrior, prior)) {
                throw new IllegalArgumentException("frame prior hash mismatch");
            }
            int tag = Byte.toUnsignedInt(bodyBytes[40]);
            byte[] payload = Arrays.copyOfRange(bodyBytes, 41, bodyBytes.length);

            byte[] fullFrame = Arrays.copyOfRange(fileBytes, pos, trailerStart + 32);
            byte[] fullHash = sha256(fullFrame);

            frames.add(new ParsedFrame(seq, tag, payload, fullHash));
            expectedSeq++;
            expectedPrior = fullHash;
            pos = trailerStart + 32;
        }
        return frames;
    }

    /**
     * Verifies a registry header prefix against the expected base identity and target, returning
     * the byte offset where frames begin.
     *
     * @param fileBytes full registry log bytes
     * @param expectedBaseIdentity expected base root identity
     * @param expectedTarget expected host target tuple
     * @return offset of first frame
     */
    public static int verifyRegistryHeader(
            byte[] fileBytes,
            String expectedBaseIdentity,
            TargetRef expectedTarget) {
        byte[] expected = encodeRegistryHeader(expectedBaseIdentity, expectedTarget);
        if (fileBytes.length < expected.length) {
            throw new IllegalArgumentException("truncated registry header");
        }
        if (!Arrays.equals(fileBytes, 0, expected.length, expected, 0, expected.length)) {
            throw new IllegalArgumentException("registry header mismatch");
        }
        return expected.length;
    }

    /**
     * Verifies a slot header prefix against the expected base identity, target, and slot digest,
     * returning the byte offset where frames begin.
     *
     * @param fileBytes full slot log bytes
     * @param expectedBaseIdentity expected base root identity
     * @param expectedTarget expected host target tuple
     * @param expectedSlotDigest expected 32-byte slot digest
     * @return offset of first frame
     */
    public static int verifySlotHeader(
            byte[] fileBytes,
            String expectedBaseIdentity,
            TargetRef expectedTarget,
            byte[] expectedSlotDigest) {
        byte[] expected = encodeSlotHeader(expectedBaseIdentity, expectedTarget, expectedSlotDigest);
        if (fileBytes.length < expected.length) {
            throw new IllegalArgumentException("truncated slot header");
        }
        if (!Arrays.equals(fileBytes, 0, expected.length, expected, 0, expected.length)) {
            throw new IllegalArgumentException("slot header mismatch");
        }
        return expected.length;
    }

    /**
     * Validates a host-supplied filesystem identity string (1 to 256 UTF-8 bytes, valid scalars,
     * no control characters).
     *
     * @param identity candidate identity string
     * @return validated identity string
     */
    public static String validateIdentity(String identity) {
        return SegmentRules.requireOpaqueToken(identity, "identity");
    }

    /**
     * Validates that {@code bytes} is non-null and exactly 32 bytes long.
     *
     * @param bytes candidate 32-byte array
     * @param name field name
     */
    private static void requireBytes32(byte[] bytes, String name) {
        Objects.requireNonNull(bytes, name);
        if (bytes.length != 32) {
            throw new IllegalArgumentException(name + " must be 32 bytes");
        }
    }

    /**
     * Reads a big-endian 32-bit integer from {@code buf} at {@code off}.
     *
     * @param buf source array
     * @param off starting index
     * @return decoded int value
     */
    private static int readIntBE(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 24)
                | ((buf[off + 1] & 0xFF) << 16)
                | ((buf[off + 2] & 0xFF) << 8)
                | (buf[off + 3] & 0xFF);
    }

    /**
     * Reads a big-endian 64-bit signed integer from {@code buf} at {@code off}.
     *
     * @param buf source array
     * @param off starting index
     * @return decoded long value
     */
    private static long readLongBE(byte[] buf, int off) {
        return (((long) buf[off] & 0xFFL) << 56)
                | (((long) buf[off + 1] & 0xFFL) << 48)
                | (((long) buf[off + 2] & 0xFFL) << 40)
                | (((long) buf[off + 3] & 0xFFL) << 32)
                | (((long) buf[off + 4] & 0xFFL) << 24)
                | (((long) buf[off + 5] & 0xFFL) << 16)
                | (((long) buf[off + 6] & 0xFFL) << 8)
                | ((long) buf[off + 7] & 0xFFL);
    }

    /** Verified decoded journal frame carrying its sequence, tag, payload, and full-frame hash. */
    public record ParsedFrame(long sequence, int tag, byte[] payload, byte[] fullHash) {
        /**
         * Defensively clones binary arrays on frame creation.
         */
        public ParsedFrame {
            payload = payload.clone();
            fullHash = fullHash.clone();
        }
    }

    /** Pair of encoded subtree bytes and lexically sorted rights used while sorting request grants. */
    private record EncodedGrant(byte[] subtreeBytes, List<String> sortedRights) {}

    /** Big-endian binary encoder accumulating framed fields into a byte buffer. */
    private static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream(256);

        /** Creates a new empty writer. */
        private Writer() {}

        /**
         * Appends a single unsigned byte.
         *
         * @param v value in {@code 0..255}
         */
        private void writeU8(int v) {
            out.write(v & 0xFF);
        }

        /**
         * Appends a big-endian 32-bit unsigned integer.
         *
         * @param v non-negative integer
         */
        private void writeU32(int v) {
            out.write((v >>> 24) & 0xFF);
            out.write((v >>> 16) & 0xFF);
            out.write((v >>> 8) & 0xFF);
            out.write(v & 0xFF);
        }

        /**
         * Appends a big-endian 64-bit signed integer.
         *
         * @param v signed 64-bit value
         */
        private void writeI64(long v) {
            out.write((int) ((v >>> 56) & 0xFF));
            out.write((int) ((v >>> 48) & 0xFF));
            out.write((int) ((v >>> 40) & 0xFF));
            out.write((int) ((v >>> 32) & 0xFF));
            out.write((int) ((v >>> 24) & 0xFF));
            out.write((int) ((v >>> 16) & 0xFF));
            out.write((int) ((v >>> 8) & 0xFF));
            out.write((int) (v & 0xFF));
        }

        /**
         * Appends raw bytes without a length prefix.
         *
         * @param bytes raw bytes
         */
        private void writeRaw(byte[] bytes) {
            out.writeBytes(bytes);
        }

        /**
         * Appends a length-prefixed strict UTF-8 string.
         *
         * @param value string to encode
         */
        private void writeString(String value) {
            byte[] utf8 = SegmentRules.encodeStrictUtf8(value, "string");
            writeU32(utf8.length);
            out.writeBytes(utf8);
        }

        /**
         * Appends a flattened {@link TargetRef}.
         *
         * @param target target reference
         */
        private void writeTarget(TargetRef target) {
            writeString(target.deviceId());
            writeString(target.applicationId());
            writeString(target.instanceId());
        }

        /**
         * Appends a flattened {@link WorkspaceRef}.
         *
         * @param ref workspace reference
         */
        private void writeWorkspaceRef(WorkspaceRef ref) {
            writeTarget(ref.target());
            writeString(ref.workspaceId());
            writeI64(ref.generation());
        }

        /**
         * Returns the accumulated bytes.
         *
         * @return byte array copy
         */
        private byte[] toByteArray() {
            return out.toByteArray();
        }
    }

    /** Strict big-endian binary decoder enforcing bounds and EOF checks. */
    private static final class Reader {
        private final byte[] buf;
        private final ByteBuffer bb;

        /**
         * Wraps {@code buf} for sequential decoding.
         *
         * @param buf source bytes
         */
        private Reader(byte[] buf) {
            this.buf = buf;
            this.bb = ByteBuffer.wrap(buf);
        }

        /**
         * Returns the current byte cursor position.
         *
         * @return byte offset
         */
        private int position() {
            return bb.position();
        }

        /**
         * Reads one unsigned byte.
         *
         * @return value in {@code 0..255}
         */
        private int readU8() {
            if (bb.remaining() < 1) {
                throw new IllegalArgumentException("truncated u8");
            }
            return Byte.toUnsignedInt(bb.get());
        }

        /**
         * Reads a big-endian 32-bit integer constrained to {@code [min, max]}.
         *
         * @param min minimum allowed value
         * @param max maximum allowed value
         * @return decoded integer
         */
        private int readU32Bounded(int min, int max) {
            if (bb.remaining() < 4) {
                throw new IllegalArgumentException("truncated u32");
            }
            int v = bb.getInt();
            if (v < min || v > max) {
                throw new IllegalArgumentException("u32 value out of bounds");
            }
            return v;
        }

        /**
         * Reads a big-endian signed 64-bit integer.
         *
         * @return decoded long
         */
        private long readI64() {
            if (bb.remaining() < 8) {
                throw new IllegalArgumentException("truncated i64");
            }
            return bb.getLong();
        }

        /**
         * Reads exactly {@code len} raw bytes.
         *
         * @param len required byte length
         * @return newly allocated byte array
         */
        private byte[] readRaw(int len) {
            if (len < 0 || bb.remaining() < len) {
                throw new IllegalArgumentException("truncated raw bytes");
            }
            byte[] out = new byte[len];
            bb.get(out);
            return out;
        }

        /**
         * Reads a length-prefixed strict UTF-8 string capped at {@code maxBytes}.
         *
         * @param maxBytes maximum allowed UTF-8 byte length
         * @return decoded string
         */
        private String readString(int maxBytes) {
            int len = readU32Bounded(0, maxBytes);
            byte[] bytes = readRaw(len);
            return SegmentRules.decodeStrictUtf8(bytes, "string");
        }

        /**
         * Reads a flattened {@link TargetRef}.
         *
         * @return validated target reference
         */
        private TargetRef readTarget() {
            String deviceId = readString(SegmentRules.MAX_ID_LENGTH);
            String appId = readString(SegmentRules.MAX_ID_LENGTH);
            String instanceId = readString(SegmentRules.MAX_ID_LENGTH);
            return new TargetRef(deviceId, appId, instanceId);
        }

        /**
         * Reads a flattened {@link WorkspaceRef}.
         *
         * @return validated workspace reference
         */
        private WorkspaceRef readWorkspaceRef() {
            TargetRef target = readTarget();
            String workspaceId = readString(SegmentRules.MAX_ID_LENGTH);
            long generation = readI64();
            return new WorkspaceRef(target, workspaceId, generation);
        }

        /**
         * Reads a flattened {@link FileRef}.
         *
         * @return validated file reference
         */
        private FileRef readFileRef() {
            WorkspaceRef ref = readWorkspaceRef();
            String areaName = readString(32);
            Area area;
            try {
                area = Area.valueOf(areaName);
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("unknown area");
            }
            int segCount = readU32Bounded(0, SegmentRules.MAX_SEGMENTS);
            List<String> segments = new ArrayList<>(segCount);
            for (int i = 0; i < segCount; i++) {
                segments.add(readString(SegmentRules.MAX_SEGMENT_UTF8_BYTES));
            }
            return new FileRef(ref, area, segments);
        }

        /**
         * Ensures no unconsumed trailing bytes remain in the buffer.
         */
        private void requireEof() {
            if (bb.hasRemaining()) {
                throw new IllegalArgumentException("unexpected trailing bytes");
            }
        }
    }
}
