package io.github.izuloom.korda.signalr.internal.binding;

import io.github.izuloom.korda.signalr.CancellationToken;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe cooperative cancellation state backing {@link io.github.izuloom.korda.signalr.CancellationSource}
 * and {@link CancellationToken}.
 */
public final class CancellationState implements CancellationToken {

    private static final Registration NO_OP_REGISTRATION = new NoOpRegistration();

    private final Object lock = new Object();
    private volatile boolean cancelled;
    private LinkedHashSet<RegistrationNode> registrations;

    /**
     * Creates a new live cancellation state.
     */
    public CancellationState() {}

    /**
     * Returns whether cancellation has been signalled.
     *
     * @return {@code true} once cancelled
     */
    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    /**
     * Registers {@code callback} to execute once upon cancellation, or runs it immediately outside locks on the
     * calling thread if already cancelled.
     *
     * @param callback non-null cancellation callback
     * @return idempotent registration handle
     */
    @Override
    public Registration onCancel(Runnable callback) {
        Objects.requireNonNull(callback, "callback");
        RegistrationNode node = null;
        boolean runImmediately = false;
        synchronized (lock) {
            if (cancelled) {
                runImmediately = true;
            } else {
                if (registrations == null) {
                    registrations = new LinkedHashSet<>();
                }
                node = new RegistrationNode(this, callback);
                registrations.add(node);
            }
        }
        if (runImmediately) {
            invokeSafely(callback);
            return NO_OP_REGISTRATION;
        }
        return node;
    }

    /**
     * Atomically transitions from live to cancelled and invokes all still-claimed callbacks outside locks on the
     * calling thread in registration order.
     *
     * @return {@code true} if this call performed the live-to-cancelled transition, {@code false} if already cancelled
     */
    public boolean cancel() {
        List<RegistrationNode> snapshot;
        synchronized (lock) {
            if (cancelled) {
                return false;
            }
            cancelled = true;
            if (registrations == null || registrations.isEmpty()) {
                registrations = null;
                return true;
            }
            snapshot = new ArrayList<>(registrations);
            registrations.clear();
            registrations = null;
        }
        for (RegistrationNode node : snapshot) {
            node.claimAndRun();
        }
        return true;
    }

    /**
     * Removes a closed registration node from the active set while still live so references are released promptly.
     *
     * @param node registration node whose callback was claimed by {@link Registration#close()}
     */
    private void remove(RegistrationNode node) {
        synchronized (lock) {
            if (registrations != null) {
                registrations.remove(node);
            }
        }
    }

    /**
     * Invokes {@code callback} while isolating non-VM failures and rethrowing only {@link VirtualMachineError}.
     *
     * @param callback callback to invoke outside locks
     */
    private static void invokeSafely(Runnable callback) {
        try {
            callback.run();
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable ignored) {
            // Isolate callback failures per SR-API while allowing remaining listeners to proceed.
        }
    }

    /** Stateless no-op registration returned when registering on an already-cancelled token. */
    private static final class NoOpRegistration implements Registration {

        /** Creates the singleton no-op registration. */
        private NoOpRegistration() {}

        /** Performs no action because the callback has already run inline. */
        @Override
        public void close() {}
    }

    /**
     * Per-registration arbitration node ensuring exactly one of {@link #close()} or {@link #claimAndRun()} wins.
     */
    private static final class RegistrationNode implements Registration {

        private final CancellationState state;
        private final AtomicReference<Runnable> callbackRef;

        /**
         * Creates an active registration node owning {@code callback}.
         *
         * @param state owning cancellation state
         * @param callback non-null callback
         */
        private RegistrationNode(CancellationState state, Runnable callback) {
            this.state = state;
            this.callbackRef = new AtomicReference<>(callback);
        }

        /**
         * Atomically claims and removes the callback if cancellation has not already claimed it.
         */
        @Override
        public void close() {
            if (callbackRef.getAndSet(null) != null) {
                state.remove(this);
            }
        }

        /**
         * Atomically claims and executes the callback if {@link #close()} has not already removed it.
         */
        private void claimAndRun() {
            Runnable callback = callbackRef.getAndSet(null);
            if (callback != null) {
                invokeSafely(callback);
            }
        }
    }
}
