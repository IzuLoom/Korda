package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.internal.usage.DefaultUsageLedger;
import java.time.Clock;
import java.util.concurrent.Executor;

/**
 * Factory for opening independent partition-scoped {@link UsageLedger} instances.
 *
 * <p>Validates arguments synchronously without performing I/O or scheduling cloud requests.
 * All supplied host resources ({@code store}, {@code access}, {@code clock}, {@code worker}) are
 * borrowed and remain owned by the caller.</p>
 */
public final class UsageLedgers {
    /** Prevents instantiation of this static factory class. */
    private UsageLedgers() {
        throw new UnsupportedOperationException("Static factory class");
    }

    /**
     * Constructs a {@link UsageLedger} bound to one trusted partition.
     *
     * @param partition non-blank opaque partition identifier
     * @param store borrowed durable or ephemeral {@link UsageStore}
     * @param access borrowed host {@link UsageAccess} authorization and context callback
     * @param clock borrowed UTC {@link Clock}
     * @param worker borrowed bounded {@link Executor} for ledger work and watch dispatch
     * @return a new {@link UsageLedger} requiring {@link UsageLedger#recover()} before writes
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if {@code partition} is blank or invalid UTF-8
     */
    public static UsageLedger open(
            String partition,
            UsageStore store,
            UsageAccess access,
            Clock clock,
            Executor worker) {
        return DefaultUsageLedger.open(partition, store, access, clock, worker);
    }
}
