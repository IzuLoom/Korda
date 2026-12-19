package io.github.izuloom.korda.signalr.spring;

import io.github.izuloom.korda.signalr.spring.internal.SignalRRuntime;
import io.github.izuloom.korda.signalr.spring.internal.SignalRRuntimeTestAccess;
import java.time.Duration;
import org.springframework.beans.factory.ListableBeanFactory;

/**
 * Test-only bridge forwarding short-timeout {@link SignalRRuntime} construction from the public test package to the
 * internal test helper package.
 */
final class TestRuntimeFactory {

    /** Prevents instantiation. */
    private TestRuntimeFactory() {
    }

    /**
     * Creates a {@link SignalRRuntime} with custom shutdown timeouts for controlled unresponsive-worker tests.
     *
     * @param beanFactory owning bean factory
     * @param serverTimeout server shutdown wait budget
     * @param poolTimeout total pool termination wait budget
     * @return configured runtime instance
     */
    static SignalRRuntime createWithShortTimeouts(
            ListableBeanFactory beanFactory, Duration serverTimeout, Duration poolTimeout) {
        return SignalRRuntimeTestAccess.create(beanFactory, serverTimeout, poolTimeout);
    }
}
