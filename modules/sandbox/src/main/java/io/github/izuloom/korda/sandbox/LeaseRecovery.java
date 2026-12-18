package io.github.izuloom.korda.sandbox;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Package-private crash-recovery, fenced claim, group termination, revocation, quarantine, and
 * monotone cleanup-receipt engine backing {@link Reaper}.
 */
final class LeaseRecovery {

    private static final String DOMAIN_CLEANUP = "sandbox/cleanup/1";
    private static final HexFormat HEX = HexFormat.of();

    private final LeaseJournal journal;
    private final HostControls controls;
    private final Clock clock;
    private final String ownerNonce;

    /**
     * Constructs a recovery coordinator bound to the injected journal, host controls, UTC clock,
     * and a fresh 128-bit lowercase hex process owner nonce.
     *
     * @param journal durable lease journal
     * @param controls trusted host controls SPI
     * @param clock UTC clock
     */
    LeaseRecovery(LeaseJournal journal, HostControls controls, Clock clock) {
        this.journal = Objects.requireNonNull(journal, "journal");
        this.controls = Objects.requireNonNull(controls, "controls");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.ownerNonce = generateOwnerNonce();
    }

    /**
     * Reconciles one sandbox lease by {@code id}: returns existing terminal {@link Cleanup#CLEAN}
     * receipts, fails {@code INVALID_STATE} for unknown IDs, fails {@code BUSY} for live non-due
     * owners, and otherwise claims and settles the reservation.
     *
     * @param id validated sandbox lease identifier
     * @return durable {@link CleanupReceipt}
     */
    CleanupReceipt reconcileOne(String id) {
        Instant now = wholeMillisNow();
        Optional<LeaseEntry> existingOpt;
        try {
            existingOpt = journal.get(id);
        } catch (SandboxException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new SandboxException("CLEANUP_PENDING", "reconcile-read-" + id);
        }

        if (existingOpt.isEmpty()) {
            throw new SandboxException("INVALID_STATE", "reconcile-unknown-" + id);
        }
        LeaseEntry observed = existingOpt.get();
        if (isTerminalClean(observed)) {
            return observed.receipt().get();
        }

        Optional<LeaseEntry> claimedOpt;
        try {
            claimedOpt = journal.claimExpired(observed, ownerNonce, now);
        } catch (SandboxException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            safeQuarantine(observed, "CLAIM_UNVERIFIED");
            throw new SandboxException("CLEANUP_PENDING", "reconcile-claim-" + id);
        }

        if (claimedOpt.isEmpty()) {
            // Re-read to distinguish terminal settlement by a peer from an active live non-due owner.
            Optional<LeaseEntry> latest;
            try {
                latest = journal.get(id);
            } catch (SandboxException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                throw new SandboxException("CLEANUP_PENDING", "reconcile-reread-" + id);
            }
            if (latest.isPresent() && isTerminalClean(latest.get())) {
                return latest.get().receipt().get();
            }
            throw new SandboxException("BUSY", "reconcile-live-" + id);
        }

        return settleClaimed(claimedOpt.get(), now);
    }

    /**
     * Scans up to {@code limit} due entries in journal order, claiming and settling eligible
     * entries while omitting unchanged live owners and lost CAS claims. Continues past individual
     * faults and fails with {@code CLEANUP_PENDING} if any fault lacked a durable disposition.
     *
     * @param limit bounded page size ({@code 1..256})
     * @return immutable ordered list of committed {@link CleanupReceipt} records
     */
    List<CleanupReceipt> sweepPage(int limit) {
        Instant now = wholeMillisNow();
        List<LeaseEntry> due;
        try {
            due = journal.listExpired(now, limit);
        } catch (SandboxException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new SandboxException("CLEANUP_PENDING", "sweep-list");
        }

        List<CleanupReceipt> receipts = new ArrayList<>();
        boolean undurableFault = false;

        for (LeaseEntry observed : due) {
            if (observed == null || isTerminalClean(observed)) {
                continue;
            }
            Optional<LeaseEntry> claimedOpt;
            try {
                claimedOpt = journal.claimExpired(observed, ownerNonce, now);
            } catch (RuntimeException ex) {
                undurableFault = true;
                continue;
            }
            if (claimedOpt.isEmpty()) {
                // Live non-due owner or lost CAS race: omit from sweep results and never signal.
                continue;
            }
            try {
                CleanupReceipt receipt = settleClaimed(claimedOpt.get(), now);
                receipts.add(receipt);
            } catch (RuntimeException ex) {
                undurableFault = true;
            }
        }

        if (undurableFault) {
            throw new SandboxException("CLEANUP_PENDING", "sweep-fault");
        }
        return List.copyOf(receipts);
    }

    /**
     * Executes matched-group termination, emptiness proof, credential revocation, and durable
     * receipt commit for a {@code claimed} lease entry owned by this reaper.
     *
     * @param claimed freshly claimed lease entry
     * @param now current UTC millisecond instant
     * @return durable {@link CleanupReceipt} (either {@link Cleanup#CLEAN} or {@link Cleanup#CLEANUP_PENDING})
     */
    private CleanupReceipt settleClaimed(LeaseEntry claimed, Instant now) {
        if (isTerminalClean(claimed)) {
            return claimed.receipt().get();
        }

        // 1. Check group emptiness; terminate matched group only if non-empty.
        boolean emptyBefore;
        try {
            emptyBefore = controls.empty(claimed);
        } catch (RuntimeException ex) {
            safeQuarantine(claimed, "GROUP_UNVERIFIABLE");
            return commitPendingOrThrow(claimed, now, List.of("GROUP_PROOF"));
        }

        if (!emptyBefore) {
            try {
                controls.terminate(claimed);
            } catch (RuntimeException ex) {
                safeQuarantine(claimed, "TERMINATE_FAILED");
                return commitPendingOrThrow(claimed, now, List.of("GROUP_PROOF"));
            }

            boolean emptyAfter;
            try {
                emptyAfter = controls.empty(claimed);
            } catch (RuntimeException ex) {
                safeQuarantine(claimed, "GROUP_UNVERIFIABLE");
                return commitPendingOrThrow(claimed, now, List.of("GROUP_PROOF"));
            }
            if (!emptyAfter) {
                safeQuarantine(claimed, "GROUP_NOT_EMPTY");
                return commitPendingOrThrow(claimed, now, List.of("GROUP_PROOF"));
            }
        }

        // 2. Group is positively proven empty -> revoke authority and release group idempotently.
        try {
            controls.revoke(claimed);
        } catch (RuntimeException ex) {
            safeQuarantine(claimed, "AUTHORITY_REVOKE_FAILED");
            return commitPendingOrThrow(claimed, now, List.of("AUTHORITY_RELEASE"));
        }

        // 3. Commit DESTROYED + CLEAN receipt in one CAS while preserving launchIntentDigest.
        long nextReceiptRev = nextReceiptRevision(claimed);
        CleanupReceipt clean =
                buildReceipt(claimed.id(), nextReceiptRev, Cleanup.CLEAN, now, List.of());
        Status destroyedStatus =
                new Status(
                        claimed.id(),
                        Phase.DESTROYED,
                        claimed.status().workspace(),
                        claimed.status().expiresAt(),
                        claimed.status().processRef(),
                        claimed.status().exit(),
                        claimed.status().warnings());
        LeaseEntry next =
                new LeaseEntry(
                        claimed.id(),
                        Math.addExact(claimed.revision(), 1L),
                        destroyedStatus,
                        claimed.hostBuild(),
                        claimed.decisionDigest(),
                        claimed.owner(),
                        claimed.groupIdentity(),
                        claimed.creationFingerprint(),
                        claimed.launchIntentDigest(),
                        now,
                        Optional.of(clean));

        boolean recorded;
        try {
            recorded = journal.record(claimed.revision(), next);
        } catch (SandboxException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            safeQuarantine(claimed, "JOURNAL_COMMIT_FAILED");
            throw new SandboxException("CLEANUP_PENDING", "commit-clean-" + claimed.id());
        }

        if (recorded) {
            return clean;
        }

        // CAS lost: re-read to see if a superseding owner already reached terminal CLEAN.
        Optional<LeaseEntry> reread = journal.get(claimed.id());
        if (reread.isPresent() && isTerminalClean(reread.get())) {
            return reread.get().receipt().get();
        }
        throw new SandboxException("CLEANUP_PENDING", "cas-lost-" + claimed.id());
    }

    /**
     * Persists a monotone {@link Cleanup#CLEANUP_PENDING} receipt without transitioning to
     * {@link Phase#DESTROYED}, or throws {@code CLEANUP_PENDING} if the durable commit fails.
     *
     * @param claimed claimed entry
     * @param now observation instant
     * @param outstanding non-empty list of outstanding cleanup codes
     * @return committed pending receipt
     */
    private CleanupReceipt commitPendingOrThrow(
            LeaseEntry claimed, Instant now, List<String> outstanding) {
        long nextReceiptRev = nextReceiptRevision(claimed);
        CleanupReceipt pending =
                buildReceipt(
                        claimed.id(),
                        nextReceiptRev,
                        Cleanup.CLEANUP_PENDING,
                        now,
                        outstanding);
        Phase keptPhase =
                claimed.status().phase() == Phase.STOPPED ? Phase.STOPPED : Phase.STOPPING;
        Status pendingStatus =
                new Status(
                        claimed.id(),
                        keptPhase,
                        claimed.status().workspace(),
                        claimed.status().expiresAt(),
                        claimed.status().processRef(),
                        claimed.status().exit(),
                        claimed.status().warnings());
        LeaseEntry next =
                new LeaseEntry(
                        claimed.id(),
                        Math.addExact(claimed.revision(), 1L),
                        pendingStatus,
                        claimed.hostBuild(),
                        claimed.decisionDigest(),
                        claimed.owner(),
                        claimed.groupIdentity(),
                        claimed.creationFingerprint(),
                        claimed.launchIntentDigest(),
                        now,
                        Optional.of(pending));
        try {
            if (journal.record(claimed.revision(), next)) {
                return pending;
            }
        } catch (RuntimeException ignored) {
            // Fall through to CLEANUP_PENDING exception when durable pending write cannot commit.
        }
        throw new SandboxException("CLEANUP_PENDING", "pending-commit-" + claimed.id());
    }

    /**
     * Attempts to quarantine {@code entry} with {@code reason} without masking the primary recovery
     * decision if quarantine itself throws.
     *
     * @param entry affected entry
     * @param reason sanitized quarantine reason code
     */
    private void safeQuarantine(LeaseEntry entry, String reason) {
        try {
            controls.quarantine(entry, reason);
        } catch (RuntimeException ignored) {
            // Quarantine failure is still guarded by CLEANUP_PENDING disposition.
        }
    }

    /**
     * Builds a deterministically hashed {@link CleanupReceipt} under domain {@code sandbox/cleanup/1}.
     *
     * @param sandboxId sandbox identifier
     * @param revision monotone receipt revision
     * @param disposition cleanup disposition
     * @param observedAt UTC millisecond timestamp
     * @param outstanding outstanding obligation codes
     * @return validated {@link CleanupReceipt}
     */
    private static CleanupReceipt buildReceipt(
            String sandboxId,
            long revision,
            Cleanup disposition,
            Instant observedAt,
            List<String> outstanding) {
        SandboxValidation.FrameWriter out = new SandboxValidation.FrameWriter();
        out.writeString(DOMAIN_CLEANUP);
        out.writeString(sandboxId);
        out.writeI64(revision);
        out.writeString(disposition.name());
        out.writeI64(observedAt.toEpochMilli());
        out.writeU32(outstanding.size());
        for (String code : outstanding) {
            out.writeString(code);
        }
        String evidenceDigest = SandboxValidation.sha256Hex(out.toByteArray());
        return new CleanupReceipt(
                sandboxId, revision, disposition, observedAt, outstanding, evidenceDigest);
    }

    /**
     * Computes the next monotone cleanup receipt revision starting at 1.
     *
     * @param entry current lease entry
     * @return {@code 1} if no prior receipt exists, otherwise {@code prior.revision() + 1}
     */
    private static long nextReceiptRevision(LeaseEntry entry) {
        return entry.receipt().map(r -> Math.addExact(r.revision(), 1L)).orElse(1L);
    }

    /**
     * Returns whether {@code entry} has already reached terminal {@link Phase#DESTROYED} with a
     * {@link Cleanup#CLEAN} receipt.
     *
     * @param entry entry to inspect
     * @return {@code true} iff terminal and clean
     */
    private static boolean isTerminalClean(LeaseEntry entry) {
        return entry.status().phase() == Phase.DESTROYED
                && entry.receipt().isPresent()
                && entry.receipt().get().disposition() == Cleanup.CLEAN;
    }

    /**
     * Samples the injected UTC clock truncated to whole milliseconds.
     *
     * @return UTC millisecond instant
     */
    private Instant wholeMillisNow() {
        return Instant.ofEpochMilli(clock.millis());
    }

    /**
     * Generates a fresh 128-bit lowercase hex process owner nonce (32 hex digits).
     *
     * @return random lowercase 32-hex owner identifier
     */
    private static String generateOwnerNonce() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        return HEX.formatHex(bytes);
    }
}
