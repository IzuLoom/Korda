package io.github.izuloom.korda.device.spring.internal;

import io.github.izuloom.korda.device.spring.DeviceGateway;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.context.SmartLifecycle;

/**
 * Phase-0 {@link SmartLifecycle} invoking {@link DeviceGateway#drain} once on shutdown and
 * releasing Spring's completion callback exactly once after disposal.
 */
public final class GatewayLifecycle implements SmartLifecycle {

    private final GatewayBindings bindings;
    private final DeviceGateway gateway;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean stopped = new AtomicBoolean();

    /**
     * Creates a phase-0 lifecycle bound to validated host bindings and gateway instance.
     *
     * @param bindings validated immutable host bindings
     * @param gateway active device gateway instance
     */
    public GatewayLifecycle(GatewayBindings bindings, DeviceGateway gateway) {
        this.bindings = Objects.requireNonNull(bindings, "bindings");
        this.gateway = Objects.requireNonNull(gateway, "gateway");
    }

    /** Starts the gateway after validation completes. */
    @Override
    public void start() {
        running.set(true);
    }

    /** Synchronously invokes stop with an empty callback. */
    @Override
    public void stop() {
        stop(() -> {});
    }

    /** Seals admission, invokes drain once, and executes {@code callback} exactly once. */
    @Override
    public void stop(Runnable callback) {
        Objects.requireNonNull(callback, "callback");
        if (!stopped.compareAndSet(false, true)) {
            callback.run();
            return;
        }
        running.set(false);
        AtomicBoolean callbackInvoked = new AtomicBoolean();
        Runnable invokeOnce = () -> {
            if (callbackInvoked.compareAndSet(false, true)) {
                callback.run();
            }
        };
        try {
            gateway.drain(bindings.drainTimeout()).whenComplete((ignored, err) -> invokeOnce.run());
        } catch (Throwable ex) {
            invokeOnce.run();
        }
    }

    /** Reports whether this lifecycle is running. */
    @Override
    public boolean isRunning() {
        return running.get();
    }

    /** Enables automatic startup at phase 0. */
    @Override
    public boolean isAutoStartup() {
        return true;
    }

    /** Returns phase 0 per the starter specification. */
    @Override
    public int getPhase() {
        return 0;
    }
}
