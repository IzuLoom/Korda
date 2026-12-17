package io.github.izuloom.korda.release.internal.run;

import io.github.izuloom.korda.release.internal.Validation;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Fair atomic allocator for global worker permits and exclusive named resource locks.
 *
 * <p>Waiting scenarios never hold a partial subset of worker permits or resource locks, eliminating
 * deadlocks regardless of resource declaration order. Conflicting requests are served in FIFO
 * ticket order while disjoint eligible requests may proceed concurrently. Permits held by stuck
 * uninterruptible workers are permanently withheld from the free pool.
 */
public final class PermitSet {

    private final int maxWorkers;
    private final ReentrantLock lock = new ReentrantLock(true);
    private final Condition changed = lock.newCondition();
    private final Set<String> heldResources = new HashSet<>();
    private final ArrayDeque<Waiter> queue = new ArrayDeque<>();
    private int availableWorkers;
    private int leakedWorkers;

    /**
     * Creates a permit allocator bounded by {@code maxWorkers}.
     *
     * @param maxWorkers total worker permits in {@code 1..256}
     */
    public PermitSet(int maxWorkers) {
        if (maxWorkers < 1 || maxWorkers > Validation.MAX_WORKERS) {
            throw new IllegalArgumentException("maxWorkers out of range: " + maxWorkers);
        }
        this.maxWorkers = maxWorkers;
        this.availableWorkers = maxWorkers;
    }

    /**
     * Atomically reserves {@code workerCount} permits and all {@code resources} in canonical
     * lexical order before {@code deadlineNanos}.
     *
     * @param workerCount required worker permits
     * @param resources exclusive resource identifiers required
     * @param deadlineNanos monotonic admission deadline in nanoseconds
     * @param clock clock source for monotonic waiting
     * @return granted lease, or {@code null} if {@code deadlineNanos} expired before admission
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    public Lease acquire(int workerCount, Set<String> resources, long deadlineNanos, ClockSource clock)
            throws InterruptedException {
        Objects.requireNonNull(resources, "resources");
        Objects.requireNonNull(clock, "clock");
        if (workerCount < 1 || workerCount > maxWorkers) {
            throw new IllegalArgumentException("workerCount out of bounds: " + workerCount);
        }
        List<String> sortedResources = new ArrayList<>(resources);
        sortedResources.sort(Validation::compareUtf8);
        List<String> immutableRes = Collections.unmodifiableList(sortedResources);

        lock.lock();
        try {
            Waiter waiter = new Waiter(workerCount, immutableRes);
            queue.addLast(waiter);
            try {
                while (true) {
                    if (canGrant(waiter)) {
                        queue.remove(waiter);
                        availableWorkers -= workerCount;
                        heldResources.addAll(immutableRes);
                        changed.signalAll();
                        return new Lease(workerCount, immutableRes);
                    }
                    long now = clock.monotonicNanos();
                    if (now >= deadlineNanos) {
                        return null;
                    }
                    clock.awaitUntil(changed, deadlineNanos);
                }
            } finally {
                queue.remove(waiter);
                changed.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Releases {@code releasedWorkers} back to the free pool while permanently retaining
     * {@code lease.workerCount() - releasedWorkers} as leaked permits (for uninterruptible stuck
     * callbacks). Named resources are released only when all workers of the lease have exited.
     *
     * @param lease previously acquired lease
     * @param releasedWorkers number of worker permits cleanly drained ({@code 0..lease.workerCount()})
     */
    public void release(Lease lease, int releasedWorkers) {
        Objects.requireNonNull(lease, "lease");
        if (releasedWorkers < 0 || releasedWorkers > lease.workerCount()) {
            throw new IllegalArgumentException("Invalid releasedWorkers: " + releasedWorkers);
        }
        lock.lock();
        try {
            if (!lease.markReleased()) {
                return;
            }
            int leaked = lease.workerCount() - releasedWorkers;
            availableWorkers += releasedWorkers;
            leakedWorkers += leaked;
            if (leaked == 0) {
                heldResources.removeAll(lease.resources());
            }
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Signals all waiting admission threads (for example when a virtual clock advances or runner
     * closes).
     */
    public void signalAll() {
        lock.lock();
        try {
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the number of worker permits currently checked out or permanently leaked.
     *
     * @return active or leaked worker permit count
     */
    public int activeWorkerPermits() {
        lock.lock();
        try {
            return maxWorkers - availableWorkers;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the number of permits permanently withheld due to uninterruptible workers.
     *
     * @return leaked permit count
     */
    public int leakedWorkerPermits() {
        lock.lock();
        try {
            return leakedWorkers;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Checks whether {@code target} can be granted immediately without violating FIFO fairness over
     * earlier queued waiters that conflict on resources or worker capacity.
     *
     * @param target candidate waiter
     * @return true if grantable now
     */
    private boolean canGrant(Waiter target) {
        if (availableWorkers < target.workerCount) {
            return false;
        }
        for (String res : target.resources) {
            if (heldResources.contains(res)) {
                return false;
            }
        }
        Iterator<Waiter> it = queue.iterator();
        while (it.hasNext()) {
            Waiter earlier = it.next();
            if (earlier == target) {
                break;
            }
            // Do not bypass an earlier waiter requesting any overlapping resource.
            for (String res : target.resources) {
                if (earlier.resourceSet.contains(res)) {
                    return false;
                }
            }
            // Do not starve an earlier waiter whose resources are free by taking permits it needs.
            if (resourcesFree(earlier.resources) && availableWorkers - target.workerCount < earlier.workerCount) {
                return false;
            }
        }
        return true;
    }

    /**
     * Checks whether all resources in {@code resources} are currently unheld.
     *
     * @param resources resource list
     * @return true if none are held
     */
    private boolean resourcesFree(List<String> resources) {
        for (String res : resources) {
            if (heldResources.contains(res)) {
                return false;
            }
        }
        return true;
    }

    /** Queued admission ticket. */
    private static final class Waiter {
        final int workerCount;
        final List<String> resources;
        final Set<String> resourceSet;

        /**
         * Creates a queued waiter for worker permits and exclusive resources.
         *
         * @param workerCount needed worker permits
         * @param resources sorted list of needed resources
         */
        Waiter(int workerCount, List<String> resources) {
            this.workerCount = workerCount;
            this.resources = resources;
            this.resourceSet = new HashSet<>(resources);
        }
    }

    /** Granted permit and resource lease released idempotently on context drain. */
    public static final class Lease {
        private final int workerCount;
        private final List<String> resources;
        private boolean released;

        /**
         * Creates a lease holding {@code workerCount} permits and {@code resources}.
         *
         * @param workerCount reserved worker count
         * @param resources reserved sorted resource list
         */
        Lease(int workerCount, List<String> resources) {
            this.workerCount = workerCount;
            this.resources = resources;
        }

        /**
         * Returns the number of worker permits reserved by this lease.
         *
         * @return reserved worker permit count
         */
        public int workerCount() {
            return workerCount;
        }

        /**
         * Returns the sorted exclusive resource list reserved by this lease.
         *
         * @return unmodifiable sorted resource list
         */
        public List<String> resources() {
            return resources;
        }

        /**
         * Atomically transitions this lease to released under the owning {@link PermitSet}'s lock.
         *
         * @return true if this call performed the release transition
         */
        boolean markReleased() {
            if (released) {
                return false;
            }
            released = true;
            return true;
        }
    }
}
