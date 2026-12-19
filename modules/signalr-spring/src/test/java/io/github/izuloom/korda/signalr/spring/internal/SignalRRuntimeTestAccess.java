package io.github.izuloom.korda.signalr.spring.internal;

import java.time.Duration;
import org.springframework.beans.factory.ListableBeanFactory;

/**
 * Package-private test accessor constructing {@link SignalRRuntime} with short shutdown budgets for controlled
 * unresponsive-worker cleanup tests.
 */
public final class SignalRRuntimeTestAccess {

    /** Prevents instantiation. */
    private SignalRRuntimeTestAccess() {
    }

    /**
     * Constructs a {@link SignalRRuntime} using explicit server and pool shutdown timeouts.
     *
     * @param beanFactory owning bean factory
     * @param serverTimeout server shutdown timeout
     * @param poolTimeout shared pool termination timeout
     * @return initialized runtime
     */
    public static SignalRRuntime create(
            ListableBeanFactory beanFactory, Duration serverTimeout, Duration poolTimeout) {
        return new SignalRRuntime(beanFactory, serverTimeout, poolTimeout);
    }
}
