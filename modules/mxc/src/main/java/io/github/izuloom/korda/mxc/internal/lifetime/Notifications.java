package io.github.izuloom.korda.mxc.internal.lifetime;

import java.util.concurrent.CompletableFuture;

/** Publishes observations away from native owners and ownership locks. */
public final class Notifications {
    private Notifications() {}

    public static <T> void succeed(CompletableFuture<T> target, T value) {
        Thread.ofVirtual().name("mxc-notification").start(() -> target.complete(value));
    }

    public static void fail(CompletableFuture<?> target, Throwable failure) {
        Thread.ofVirtual().name("mxc-notification").start(() -> target.completeExceptionally(failure));
    }
}
