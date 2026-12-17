package io.github.izuloom.korda.workspace.internal;

import io.github.izuloom.korda.workspace.HostGuard;
import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceException;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Per-slot append-only snapshot journal ({@code control/slots/<slot>.log}) with strict hash-chain
 * verification, state transition validation, and atomic 16 MiB checkpoint compaction.
 *
 * <p>Callers serialize all operations on one {@code SlotLog} under that slot's mailbox ownership.
 */
public final class SlotLog {
    /** File size threshold (16 MiB) at which a slot log automatically compacts to a checkpoint. */
    public static final long COMPACT_THRESHOLD_BYTES = 16L * 1024L * 1024L;

    private final Path slotsDir;
    private final Path logFile;
    private final String baseIdentity;
    private final TargetRef target;
    private final byte[] slotDigest;
    private final String slotHex;
    private final HostGuard guard;

    private long sequence;
    private byte[] tailHash = MappingCodec.ZERO_HASH.clone();
    private int headTag;
    private RecoveredState.SlotSnapshot headSnapshot;
    private long fileSize;

    /**
     * Binds a slot log manager to {@code slotsDir/<slotHex>.log}.
     *
     * @param slotsDir validated {@code control/slots} directory
     * @param baseIdentity verified base directory identity
     * @param target host target tuple
     * @param slotDigest raw 32-byte slot digest
     * @param guard host persistence guard
     */
    public SlotLog(
            Path slotsDir,
            String baseIdentity,
            TargetRef target,
            byte[] slotDigest,
            HostGuard guard) {
        this.slotsDir = Objects.requireNonNull(slotsDir, "slotsDir");
        this.baseIdentity = MappingCodec.validateIdentity(baseIdentity);
        this.target = Objects.requireNonNull(target, "target");
        this.slotDigest = slotDigest.clone();
        this.slotHex = MappingCodec.toHex(this.slotDigest);
        this.logFile = slotsDir.resolve(this.slotHex + ".log");
        this.guard = Objects.requireNonNull(guard, "guard");
    }

    /**
     * Creates and forces a header-only slot log file before writing its {@code REGISTER} row to
     * {@code registry.log}.
     *
     * @param traceId correlation trace ID
     */
    public void createEmpty(String traceId) {
        byte[] header = MappingCodec.encodeSlotHeader(baseIdentity, target, slotDigest);
        try {
            try (FileChannel ch = JobTree.openNewPrivateFile(logFile)) {
                SlotRegistry.writeFully(ch, header);
                ch.force(true);
            }
            guard.persist(slotsDir);
            this.sequence = 0L;
            this.tailHash = MappingCodec.ZERO_HASH.clone();
            this.headTag = 0;
            this.headSnapshot = null;
            this.fileSize = header.length;
        } catch (WorkspaceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
        }
    }

    /**
     * Reads and strictly validates the slot log header, every frame hash chain, every snapshot
     * encoding, and every state transition. Never truncates a damaged file.
     *
     * @param traceId correlation trace ID
     * @return verified {@link RecoveredState.SlotRecord} containing the last complete snapshot
     */
    public RecoveredState.SlotRecord loadAndVerify(String traceId) {
        try {
            if (!Files.isRegularFile(logFile, LinkOption.NOFOLLOW_LINKS)) {
                throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
            }
            byte[] fileBytes = Files.readAllBytes(logFile);
            int offset = MappingCodec.verifySlotHeader(fileBytes, baseIdentity, target, slotDigest);
            List<MappingCodec.ParsedFrame> frames = MappingCodec.readFrames(fileBytes, offset);

            long lastSeq = 0L;
            byte[] lastHash = MappingCodec.ZERO_HASH.clone();
            int prevTag = 0;
            RecoveredState.SlotSnapshot prevSnap = null;

            for (MappingCodec.ParsedFrame frame : frames) {
                int tag = frame.tag();
                RecoveredState.SlotSnapshot snap = MappingCodec.decodeSlotSnapshot(frame.payload());
                validateSnapshotInvariants(tag, snap);
                if (prevSnap != null) {
                    validateTransition(prevTag, prevSnap, tag, snap);
                }
                prevTag = tag;
                prevSnap = snap;
                lastSeq = frame.sequence();
                lastHash = frame.fullHash();
            }

            this.sequence = lastSeq;
            this.tailHash = lastHash;
            this.headTag = prevTag;
            this.headSnapshot = prevSnap;
            this.fileSize = fileBytes.length;

            return new RecoveredState.SlotRecord(
                    slotHex, slotDigest, 0L, null, lastSeq, lastHash, prevTag, prevSnap);
        } catch (WorkspaceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
        }
    }

    /**
     * Checks whether {@code candidateFile} is a valid header-only unregistered slot file with zero
     * frames that may safely be adopted during startup recovery.
     *
     * @param candidateFile unregistered file found under {@code control/slots/}
     * @param baseIdentity expected base identity
     * @param target expected host target
     * @param expectedSlotDigest expected 32-byte slot digest derived from the filename
     * @return {@code true} only when the file matches the exact header bytes with zero trailing bytes
     */
    public static boolean isValidHeaderOnly(
            Path candidateFile,
            String baseIdentity,
            TargetRef target,
            byte[] expectedSlotDigest) {
        try {
            if (!Files.isRegularFile(candidateFile, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            byte[] expectedHeader = MappingCodec.encodeSlotHeader(baseIdentity, target, expectedSlotDigest);
            byte[] actual = Files.readAllBytes(candidateFile);
            return java.util.Arrays.equals(expectedHeader, actual);
        } catch (Exception ex) {
            return false;
        }
    }

    /**
     * Appends and forces a verified transition snapshot frame to this slot log, compacting
     * automatically once the log reaches 16 MiB.
     *
     * @param tag target slot state tag (16..21)
     * @param snapshot complete slot snapshot
     * @param traceId correlation trace ID
     */
    public void append(int tag, RecoveredState.SlotSnapshot snapshot, String traceId) {
        validateSnapshotInvariants(tag, snapshot);
        if (headSnapshot != null) {
            validateTransition(headTag, headSnapshot, tag, snapshot);
        }
        byte[] payload = MappingCodec.encodeSlotSnapshot(snapshot);
        long nextSeq = sequence + 1L;
        byte[] frame = MappingCodec.encodeFrame(nextSeq, tailHash, tag, payload);
        byte[] nextHash = MappingCodec.sha256(frame);

        SlotRegistry.appendAndForce(logFile, frame, traceId);
        this.sequence = nextSeq;
        this.tailHash = nextHash;
        this.headTag = tag;
        this.headSnapshot = snapshot;
        this.fileSize += frame.length;

        if (this.fileSize >= COMPACT_THRESHOLD_BYTES) {
            compact(traceId);
        }
    }

    /**
     * Compacts this slot log under exclusive mailbox ownership into a single sequence-1 checkpoint
     * snapshot with reset prior hash, verifying round-trip equality before atomic replacement and
     * directory persistence.
     *
     * @param traceId correlation trace ID
     */
    public void compact(String traceId) {
        if (headSnapshot == null || headTag == 0) {
            return;
        }
        byte[] header = MappingCodec.encodeSlotHeader(baseIdentity, target, slotDigest);
        byte[] payload = MappingCodec.encodeSlotSnapshot(headSnapshot);
        byte[] frame = MappingCodec.encodeFrame(1L, MappingCodec.ZERO_HASH, headTag, payload);
        byte[] combined = new byte[header.length + frame.length];
        System.arraycopy(header, 0, combined, 0, header.length);
        System.arraycopy(frame, 0, combined, header.length, frame.length);

        Path temp = slotsDir.resolve("compact-" + slotHex + "-" + UUID.randomUUID() + ".log");
        try {
            try (FileChannel ch = JobTree.openNewPrivateFile(temp)) {
                SlotRegistry.writeFully(ch, combined);
                ch.force(true);
            }
            // Verify round-trip decoding equality before atomic replace.
            byte[] readBack = Files.readAllBytes(temp);
            int off = MappingCodec.verifySlotHeader(readBack, baseIdentity, target, slotDigest);
            List<MappingCodec.ParsedFrame> parsed = MappingCodec.readFrames(readBack, off);
            if (parsed.size() != 1) {
                throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
            }
            MappingCodec.ParsedFrame only = parsed.get(0);
            RecoveredState.SlotSnapshot decoded = MappingCodec.decodeSlotSnapshot(only.payload());
            if (only.sequence() != 1L || only.tag() != headTag || !decoded.equals(headSnapshot)) {
                throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
            }

            try {
                Files.move(temp, logFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(temp, logFile, StandardCopyOption.REPLACE_EXISTING);
            }
            guard.persist(slotsDir);
            this.sequence = 1L;
            this.tailHash = only.fullHash();
            this.fileSize = combined.length;
        } catch (WorkspaceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // Best-effort cleanup of failed temporary compaction file; original log remains untouched.
            }
        }
    }

    /**
     * Returns the current head tag of this slot log (0 if no frames exist).
     *
     * @return current tag
     */
    public int headTag() {
        return headTag;
    }

    /**
     * Returns the current head snapshot of this slot log (null if no frames exist).
     *
     * @return current snapshot or null
     */
    public RecoveredState.SlotSnapshot headSnapshot() {
        return headSnapshot;
    }

    /**
     * Returns the current sequence number of this slot log.
     *
     * @return sequence number
     */
    public long sequence() {
        return sequence;
    }

    /**
     * Returns the path to the underlying slot log file.
     *
     * @return slot log path
     */
    public Path logFile() {
        return logFile;
    }

    /**
     * Validates structural invariants required for a snapshot tagged with {@code tag}.
     *
     * @param tag slot state tag (16..21)
     * @param snapshot decoded or candidate snapshot
     */
    public static void validateSnapshotInvariants(int tag, RecoveredState.SlotSnapshot snapshot) {
        switch (tag) {
            case MappingCodec.TAG_PREPARING -> {
                if (!snapshot.identities().isEmpty() || snapshot.mappingDigest() != null) {
                    throw new IllegalArgumentException("PREPARING cannot carry identities or mapping digest");
                }
            }
            case MappingCodec.TAG_MAKING -> {
                if (snapshot.identities().isEmpty() || snapshot.identities().size() > 7 || snapshot.mappingDigest() != null) {
                    throw new IllegalArgumentException("MAKING requires 1..7 identities and no mapping digest");
                }
            }
            case MappingCodec.TAG_ACTIVE -> {
                if (snapshot.identities().size() != 7 || snapshot.mappingDigest() == null) {
                    throw new IllegalArgumentException("ACTIVE requires 7 identities and a mapping digest");
                }
            }
            case MappingCodec.TAG_REVOKING, MappingCodec.TAG_CLEANUP_PENDING, MappingCodec.TAG_RELEASED -> {
                if (snapshot.identities().size() > 7) {
                    throw new IllegalArgumentException("too many identities");
                }
            }
            default -> throw new IllegalArgumentException("unknown slot tag " + tag);
        }
    }

    /**
     * Validates that transitioning from {@code (prevTag, prev)} to {@code (nextTag, next)} obeys
     * the slot state machine, watermark monotonicity, and quarantine dominance.
     *
     * @param prevTag previous frame tag
     * @param prev previous snapshot
     * @param nextTag next frame tag
     * @param next next snapshot
     */
    public static void validateTransition(
            int prevTag,
            RecoveredState.SlotSnapshot prev,
            int nextTag,
            RecoveredState.SlotSnapshot next) {
        boolean allowed = switch (prevTag) {
            case MappingCodec.TAG_PREPARING ->
                    nextTag == MappingCodec.TAG_MAKING || nextTag == MappingCodec.TAG_REVOKING;
            case MappingCodec.TAG_MAKING ->
                    nextTag == MappingCodec.TAG_MAKING
                            || nextTag == MappingCodec.TAG_ACTIVE
                            || nextTag == MappingCodec.TAG_REVOKING;
            case MappingCodec.TAG_ACTIVE ->
                    nextTag == MappingCodec.TAG_ACTIVE || nextTag == MappingCodec.TAG_REVOKING;
            case MappingCodec.TAG_REVOKING ->
                    nextTag == MappingCodec.TAG_REVOKING
                            || nextTag == MappingCodec.TAG_CLEANUP_PENDING
                            || nextTag == MappingCodec.TAG_RELEASED;
            case MappingCodec.TAG_CLEANUP_PENDING ->
                    nextTag == MappingCodec.TAG_CLEANUP_PENDING
                            || nextTag == MappingCodec.TAG_REVOKING
                            || nextTag == MappingCodec.TAG_RELEASED;
            case MappingCodec.TAG_RELEASED -> nextTag == MappingCodec.TAG_PREPARING;
            default -> false;
        };
        if (!allowed) {
            throw new IllegalArgumentException("illegal slot state transition " + prevTag + " -> " + nextTag);
        }
        if (prevTag == MappingCodec.TAG_RELEASED && nextTag == MappingCodec.TAG_PREPARING) {
            if (next.generationWatermark() <= prev.generationWatermark()) {
                throw new IllegalArgumentException("new generation must strictly increase watermark");
            }
        } else {
            if (next.generationWatermark() != prev.generationWatermark()) {
                throw new IllegalArgumentException("watermark changed without starting a new generation");
            }
            if (prev.explicitQuarantine() && !next.explicitQuarantine()) {
                throw new IllegalArgumentException("explicit quarantine cannot be weakened");
            }
        }
    }
}
