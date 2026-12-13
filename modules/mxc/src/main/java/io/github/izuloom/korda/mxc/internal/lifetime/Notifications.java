package io.github.izuloom.korda.mxc.internal.lifetime;

import java.util.concurrent.CompletableFuture;

/** Publishes observations away from native owners and ownership locks. */
public final class Notifications {
    /** Prevents construction of the notification helper. */
    private Notifications() {}

    /** Completes a future on a virtual thread so observer callbacks do not run in the owner. */
    public static <T> void succeed(CompletableFuture<T> target, T value) {
        Thread.ofVirtual().name("mxc-notification").start(() -> target.complete(value));
    }

    /** Completes a future exceptionally on a virtual thread outside the native owner. */
    public static void fail(CompletableFuture<?> target, Throwable failure) {
        Thread.ofVirtual().name("mxc-notification").start(() -> target.completeExceptionally(failure));
    }
}
