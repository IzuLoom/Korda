package io.github.izuloom.korda.workspace.internal;

import io.github.izuloom.korda.workspace.ReleaseResult;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Immutable data carriers for durable slot snapshots, replay tombstones, release receipts, and
 * startup recovery state reconstructed from the control logs.
 */
public final class RecoveredState {
    private final Map<String, SlotRecord> slots;
    private final long registrySequence;
    private final byte[] registryTailHash;

    /**
     * Constructs a recovered host control state snapshot.
     *
     * @param slots recovered per-slot records keyed by lowercase hex slot digest
     * @param registrySequence last verified sequence number in {@code registry.log} (0 if empty)
     * @param registryTailHash full-frame SHA-256 of the last verified registry frame (or 32 zeros)
     */
    public RecoveredState(
            Map<String, SlotRecord> slots,
            long registrySequence,
            byte[] registryTailHash) {
        this.slots = Map.copyOf(slots);
        this.registrySequence = registrySequence;
        this.registryTailHash = registryTailHash.clone();
    }

    /**
     * Returns all recovered per-slot records keyed by hex slot digest.
     *
     * @return immutable map of slot hex to {@link SlotRecord}
     */
    public Map<String, SlotRecord> slots() {
        return slots;
    }

    /**
     * Returns the last verified registry frame sequence number.
     *
     * @return sequence number, or {@code 0} if no frames exist
     */
    public long registrySequence() {
        return registrySequence;
    }

    /**
     * Returns a defensive copy of the last verified registry full-frame hash.
     *
     * @return 32-byte hash
     */
    public byte[] registryTailHash() {
        return registryTailHash.clone();
    }

    /**
     * Durable per-slot recovery summary pairing registry watermarks with the slot log head.
     *
     * @param slotHex 64-character lowercase hex slot digest
     * @param slotDigest raw 32-byte slot digest
     * @param registryGeneration highest generation recorded in {@code registry.log} (0 if none)
     * @param registryRequestDigest request digest for {@code registryGeneration} (null if none)
     * @param slotSequence last verified frame sequence in {@code slots/<slot>.log} (0 if empty)
     * @param slotTailHash last verified full-frame SHA-256 in {@code slots/<slot>.log}
     * @param headTag tag of the last verified slot frame (0 if empty)
     * @param headSnapshot snapshot of the last verified slot frame (null if empty)
     */
    public record SlotRecord(
            String slotHex,
            byte[] slotDigest,
            long registryGeneration,
            byte[] registryRequestDigest,
            long slotSequence,
            byte[] slotTailHash,
            int headTag,
            SlotSnapshot headSnapshot) {
        /**
         * Defensively clones binary arrays in this recovered slot record.
         */
        public SlotRecord {
            slotDigest = slotDigest.clone();
            registryRequestDigest = registryRequestDigest == null ? null : registryRequestDigest.clone();
            slotTailHash = slotTailHash.clone();
        }
    }

    /**
     * Complete durable snapshot carried inside each slot journal transition frame.
     *
     * @param requestDigest raw 32-byte canonical WS-A request digest
     * @param generationWatermark highest issued generation watermark for this slot
     * @param leaseId 64-character lowercase hex lease token
     * @param subject authenticated subject owning the lease
     * @param effectiveExpiryMillis durable UTC expiration timestamp in epoch milliseconds
     * @param explicitQuarantine whether explicit quarantine is set (requires offline clearance)
     * @param identities ordered recorded identities (index 0 = job root, indices 1..6 = area roots)
     * @param mappingDigest optional 64-character lowercase hex mapping digest once computed
     * @param chargedBytes cumulative logical high-water bytes charged against the lease quota
     * @param replayEntries retained acquire/renew idempotency entries sorted by key digest
     * @param releaseEntries retained release receipt entries sorted by lease ID bytes
     */
    public record SlotSnapshot(
            byte[] requestDigest,
            long generationWatermark,
            String leaseId,
            String subject,
            long effectiveExpiryMillis,
            boolean explicitQuarantine,
            List<String> identities,
            String mappingDigest,
            long chargedBytes,
            List<ReplayEntry> replayEntries,
            List<ReleaseEntry> releaseEntries) {
        /**
         * Defensively copies arrays and lists in this slot snapshot.
         */
        public SlotSnapshot {
            requestDigest = requestDigest.clone();
            identities = List.copyOf(identities);
            replayEntries = List.copyOf(replayEntries);
            releaseEntries = List.copyOf(releaseEntries);
        }

        /**
         * Checks byte-level semantic equality including raw {@code requestDigest} contents.
         *
         * @param other comparison object
         * @return {@code true} if all fields match
         */
        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof SlotSnapshot that)) {
                return false;
            }
            return generationWatermark == that.generationWatermark
                    && effectiveExpiryMillis == that.effectiveExpiryMillis
                    && explicitQuarantine == that.explicitQuarantine
                    && chargedBytes == that.chargedBytes
                    && Arrays.equals(requestDigest, that.requestDigest)
                    && leaseId.equals(that.leaseId)
                    && subject.equals(that.subject)
                    && identities.equals(that.identities)
                    && java.util.Objects.equals(mappingDigest, that.mappingDigest)
                    && replayEntries.equals(that.replayEntries)
                    && releaseEntries.equals(that.releaseEntries);
        }

        /**
         * Computes a stable hash code using {@link Arrays#hashCode(byte[])} for binary components.
         *
         * @return hash code
         */
        @Override
        public int hashCode() {
            int result = Arrays.hashCode(requestDigest);
            result = 31 * result + Long.hashCode(generationWatermark);
            result = 31 * result + leaseId.hashCode();
            result = 31 * result + subject.hashCode();
            result = 31 * result + Long.hashCode(effectiveExpiryMillis);
            result = 31 * result + Boolean.hashCode(explicitQuarantine);
            result = 31 * result + identities.hashCode();
            result = 31 * result + java.util.Objects.hashCode(mappingDigest);
            result = 31 * result + Long.hashCode(chargedBytes);
            result = 31 * result + replayEntries.hashCode();
            result = 31 * result + releaseEntries.hashCode();
            return result;
        }
    }

    /**
     * Durable replay tombstone or live result entry bound to one scoped operation key.
     *
     * @param keyDigest raw 32-byte replay key digest
     * @param opDigest raw 32-byte request or renewal operation digest
     * @param retainedUntilMillis UTC epoch milliseconds until which this entry must be retained
     * @param leaseId 64-character lowercase hex lease token bound to this operation
     * @param originalExpiryMillis effective UTC expiry recorded when the operation succeeded or reserved
     */
    public record ReplayEntry(
            byte[] keyDigest,
            byte[] opDigest,
            long retainedUntilMillis,
            String leaseId,
            long originalExpiryMillis) {
        /**
         * Defensively clones binary arrays in this replay entry.
         */
        public ReplayEntry {
            keyDigest = keyDigest.clone();
            opDigest = opDigest.clone();
        }

        /**
         * Compares replay entries by array contents and scalar fields.
         *
         * @param other comparison object
         * @return {@code true} if equal
         */
        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof ReplayEntry that)) {
                return false;
            }
            return retainedUntilMillis == that.retainedUntilMillis
                    && originalExpiryMillis == that.originalExpiryMillis
                    && Arrays.equals(keyDigest, that.keyDigest)
                    && Arrays.equals(opDigest, that.opDigest)
                    && leaseId.equals(that.leaseId);
        }

        /**
         * Computes a hash code incorporating array contents.
         *
         * @return hash code
         */
        @Override
        public int hashCode() {
            int result = Arrays.hashCode(keyDigest);
            result = 31 * result + Arrays.hashCode(opDigest);
            result = 31 * result + Long.hashCode(retainedUntilMillis);
            result = 31 * result + leaseId.hashCode();
            result = 31 * result + Long.hashCode(originalExpiryMillis);
            return result;
        }
    }

    /**
     * Durable release receipt retained across generations so authorized retries observe the stored
     * disposition without mutating any successor generation.
     *
     * @param leaseId 64-character lowercase hex lease token
     * @param requestDigest raw 32-byte request digest used to authorize release replays
     * @param subject owning subject recorded at acquisition
     * @param retainedUntilMillis UTC epoch milliseconds until which a terminal receipt is retained
     * @param disposition stored release disposition ({@code CLEANUP_PENDING} or {@code RELEASED})
     */
    public record ReleaseEntry(
            String leaseId,
            byte[] requestDigest,
            String subject,
            long retainedUntilMillis,
            ReleaseResult disposition) {
        /**
         * Defensively clones {@code requestDigest}.
         */
        public ReleaseEntry {
            requestDigest = requestDigest.clone();
        }

        /**
         * Compares release entries by array contents and scalar fields.
         *
         * @param other comparison object
         * @return {@code true} if equal
         */
        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof ReleaseEntry that)) {
                return false;
            }
            return retainedUntilMillis == that.retainedUntilMillis
                    && leaseId.equals(that.leaseId)
                    && Arrays.equals(requestDigest, that.requestDigest)
                    && subject.equals(that.subject)
                    && disposition == that.disposition;
        }

        /**
         * Computes a hash code incorporating {@code requestDigest} contents.
         *
         * @return hash code
         */
        @Override
        public int hashCode() {
            int result = leaseId.hashCode();
            result = 31 * result + Arrays.hashCode(requestDigest);
            result = 31 * result + subject.hashCode();
            result = 31 * result + Long.hashCode(retainedUntilMillis);
            result = 31 * result + disposition.hashCode();
            return result;
        }
    }
}
