package io.github.izuloom.korda.execution.internal;

import io.github.izuloom.korda.execution.ExecutionId;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Bounded active-slot scheduler enforcing global slot limits, per-subject active quotas
 * ({@code min(slots, 2)}), and single-active-writer workspace fencing without letting one saturated
 * subject or locked workspace block unrelated eligible jobs.
 */
public final class AdmissionQueue {
    private final int maxSlots;
    private final int maxPerSubject;
    private final Set<ExecutionId> activeExecutions = new HashSet<>();
    private final Map<ExecutionId, LeaseRecord> activeLeases = new HashMap<>();
    private final Map<String, Integer> activeBySubject = new HashMap<>();
    private final Set<WorkspaceRef> activeWorkspaces = new HashSet<>();
    private final Set<WorkspaceRef> sealedWorkspaces = new HashSet<>();

    /**
     * Creates a bounded admission queue tracker for {@code maxSlots} active execution slots.
     *
     * @param maxSlots configured active slot capacity ({@code 1..256})
     */
    public AdmissionQueue(int maxSlots) {
        if (maxSlots < 1 || maxSlots > Validation.MAX_SLOTS) {
            throw new IllegalArgumentException("maxSlots must be 1..256");
        }
        this.maxSlots = maxSlots;
        this.maxPerSubject = Math.min(maxSlots, 2);
    }

    /**
     * Attempts to reserve one active slot for {@code id}, subject {@code subject}, and
     * {@code workspace} if capacity, per-subject quota, and workspace fencing permit.
     *
     * @param id execution identifier
     * @param subject authenticated subject identifier
     * @param workspace target workspace reference
     * @return {@code true} if the slot was reserved; {@code false} if ineligible or full
     */
    public synchronized boolean tryAcquire(
            ExecutionId id, String subject, WorkspaceRef workspace) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(subject, "subject");
        Objects.requireNonNull(workspace, "workspace");
        if (activeExecutions.contains(id)) {
            return false;
        }
        if (activeExecutions.size() >= maxSlots) {
            return false;
        }
        if (activeWorkspaces.contains(workspace) || sealedWorkspaces.contains(workspace)) {
            return false;
        }
        int subjectActive = activeBySubject.getOrDefault(subject, 0);
        if (subjectActive >= maxPerSubject) {
            return false;
        }
        activeExecutions.add(id);
        activeLeases.put(id, new LeaseRecord(subject, workspace));
        activeBySubject.put(subject, subjectActive + 1);
        activeWorkspaces.add(workspace);
        return true;
    }

    /**
     * Releases the active slot held by {@code id}, optionally keeping {@code workspace} sealed
     * when cleanup could not be verified ({@code CLEANUP_PENDING}).
     *
     * @param id execution identifier
     * @param sealWorkspace {@code true} to quarantine the workspace until verified cleanup
     */
    public synchronized void release(ExecutionId id, boolean sealWorkspace) {
        Objects.requireNonNull(id, "id");
        LeaseRecord record = activeLeases.remove(id);
        if (record == null) {
            return;
        }
        activeExecutions.remove(id);
        activeWorkspaces.remove(record.workspace());
        if (sealWorkspace) {
            sealedWorkspaces.add(record.workspace());
        }
        int count = activeBySubject.getOrDefault(record.subject(), 0);
        if (count <= 1) {
            activeBySubject.remove(record.subject());
        } else {
            activeBySubject.put(record.subject(), count - 1);
        }
    }

    /**
     * Unseals a previously quarantined workspace after verified cleanup reconciliation succeeds.
     *
     * @param workspace workspace reference proven clean
     */
    public synchronized void unsealWorkspace(WorkspaceRef workspace) {
        Objects.requireNonNull(workspace, "workspace");
        sealedWorkspaces.remove(workspace);
    }

    /**
     * Returns whether {@code workspace} is currently quarantined pending verified cleanup.
     *
     * @param workspace workspace reference to inspect
     * @return {@code true} if sealed
     */
    public synchronized boolean isWorkspaceSealed(WorkspaceRef workspace) {
        return sealedWorkspaces.contains(workspace);
    }

    /**
     * Returns whether {@code id} currently holds an active slot.
     *
     * @param id execution identifier
     * @return {@code true} if active
     */
    public synchronized boolean isActive(ExecutionId id) {
        return activeExecutions.contains(id);
    }

    /**
     * Returns the current number of active execution slots in use.
     *
     * @return active slot count
     */
    public synchronized int activeCount() {
        return activeExecutions.size();
    }

    /** Active slot ownership tuple pairing subject and workspace. */
    private record LeaseRecord(String subject, WorkspaceRef workspace) {}
}
