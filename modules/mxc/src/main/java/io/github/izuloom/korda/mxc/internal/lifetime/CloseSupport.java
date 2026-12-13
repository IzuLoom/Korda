package io.github.izuloom.korda.mxc.internal.lifetime;

import io.github.izuloom.korda.mxc.CleanupFailure;
import io.github.izuloom.korda.mxc.CleanupReport;
import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.MxcCleanupException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** One aggregate observation budget, independent of physical native release. */
public final class CloseSupport {
    /** Prevents construction of the synchronous cleanup observer. */
    private CloseSupport() {}

    /**
     * Waits for cleanup within the caller's budget and reports incomplete cleanup or recorded failures.
     */
    public static void await(CompletionStage<CleanupReport> cleanup, Duration timeout) {
        try {
            CleanupReport report = cleanup.toCompletableFuture().get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            if (!report.nativeResourcesReleased()) throw new IllegalStateException("Premature cleanup completion");
            if (!report.failures().isEmpty()) {
                CleanupFailure first = report.failures().getFirst();
                throw new MxcCleanupException(first.code(), "MXC cleanup completed with reported failures",
                        cleanup, first.nativeDetail(), Optional.empty());
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new MxcCleanupException(ErrorCode.CANCELLED, "MXC cleanup observation was interrupted",
                    cleanup, Optional.empty(), Optional.of(interrupted));
        } catch (TimeoutException timeoutFailure) {
            throw new MxcCleanupException(ErrorCode.CLEANUP_TIMEOUT, "MXC cleanup remains in progress",
                    cleanup, Optional.empty(), Optional.empty());
        } catch (ExecutionException failure) {
            throw new MxcCleanupException(ErrorCode.INTERNAL_ERROR, "MXC cleanup observation failed",
                    cleanup, Optional.empty(), Optional.of(failure.getCause()));
        }
    }
}
