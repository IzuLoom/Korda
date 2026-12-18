package io.github.izuloom.korda.mcp.device.internal;

import io.github.izuloom.korda.device.CallHandle;
import io.github.izuloom.korda.mcp.CancelStatus;
import io.github.izuloom.korda.mcp.Progress;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolResult;
import io.github.izuloom.korda.mcp.device.DeviceOutput;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Outbound {@link ToolCall} implementation correlating one MCP invocation to one hop-local
 * DEV-C01 {@link CallHandle} with serialized pre/post-dispatch cancellation, coalesced progress
 * via {@link AttemptObserver}, and single-settlement terminal result delivery.
 */
public final class DeviceToolCall implements ToolCall {

    /**
     * Callback invoked when a caller requests cancellation on this active tool call.
     */
    @FunctionalInterface
    public interface CancelAction {
        /**
         * Requests cancellation on the underlying outbound operation.
         *
         * @return stage resolving to the projected {@link CancelStatus}
         */
        CompletionStage<CancelStatus> cancel();
    }

    private final CompletableFuture<ToolResult> resultFuture = new CompletableFuture<>();
    private final AttemptObserver progressObserver;
    private final CancelAction cancelAction;
    private final AtomicBoolean settled = new AtomicBoolean();
    private final AtomicReference<CompletableFuture<CancelStatus>> sharedCancel = new AtomicReference<>();
    private final AtomicReference<CallHandle<DeviceOutput>> deviceHandle = new AtomicReference<>();

    /**
     * Creates an active outbound {@link ToolCall}.
     *
     * @param progressObserver paired-hop progress observer bound to {@code U}
     * @param cancelAction callback handling pre-dispatch and post-dispatch cancellation
     */
    public DeviceToolCall(AttemptObserver progressObserver, CancelAction cancelAction) {
        this.progressObserver = Objects.requireNonNull(progressObserver, "progressObserver");
        this.cancelAction = Objects.requireNonNull(cancelAction, "cancelAction");
    }

    /**
     * Attaches the live DEV-C01 {@link CallHandle} once {@code DeviceClient.call} returns.
     *
     * @param handle active DEV-C01 call handle
     */
    public void attachHandle(CallHandle<DeviceOutput> handle) {
        deviceHandle.set(handle);
    }

    /**
     * Returns the attached DEV-C01 {@link CallHandle}, or {@code null} if not yet dispatched.
     *
     * @return attached call handle or {@code null}
     */
    public CallHandle<DeviceOutput> attachedHandle() {
        return deviceHandle.get();
    }

    /**
     * Returns the paired-hop {@link AttemptObserver} for attaching upstream progress.
     *
     * @return attempt observer
     */
    public AttemptObserver progressObserver() {
        return progressObserver;
    }

    /**
     * Settles this tool call exactly once with {@code result} and completes progress observation.
     *
     * @param result terminal MCP tool result
     * @return {@code true} if this call won settlement
     */
    public boolean completeResult(ToolResult result) {
        Objects.requireNonNull(result, "result");
        if (settled.compareAndSet(false, true)) {
            progressObserver.finish();
            resultFuture.complete(result);
            return true;
        }
        return false;
    }

    /**
     * Returns whether this tool call has already reached a terminal result.
     *
     * @return {@code true} if settled
     */
    public boolean isSettled() {
        return settled.get();
    }

    /** Returns the read-only terminal {@link ToolResult} stage. */
    @Override
    public CompletionStage<ToolResult> result() {
        return resultFuture.minimalCompletionStage();
    }

    /** Returns the single-subscriber coalescing {@link Progress} publisher. */
    @Override
    public Flow.Publisher<Progress> progress() {
        return progressObserver;
    }

    /**
     * Requests cancellation at most once, sharing the same stage across repeated calls and
     * returning {@link CancelStatus#ALREADY_TERMINAL} once settled.
     *
     * @return stage resolving to the projected {@link CancelStatus}
     */
    @Override
    public CompletionStage<CancelStatus> cancel() {
        if (settled.get()) {
            return CompletableFuture.completedFuture(CancelStatus.ALREADY_TERMINAL).minimalCompletionStage();
        }
        CompletableFuture<CancelStatus> existing = sharedCancel.get();
        if (existing != null) {
            return existing.minimalCompletionStage();
        }
        CompletableFuture<CancelStatus> created = new CompletableFuture<>();
        if (!sharedCancel.compareAndSet(null, created)) {
            return sharedCancel.get().minimalCompletionStage();
        }
        if (settled.get()) {
            created.complete(CancelStatus.ALREADY_TERMINAL);
            return created.minimalCompletionStage();
        }
        try {
            CompletionStage<CancelStatus> stage = cancelAction.cancel();
            if (stage == null) {
                created.complete(CancelStatus.UNKNOWN);
            } else {
                stage.whenComplete((status, err) -> {
                    if (err != null || status == null) {
                        created.complete(CancelStatus.UNKNOWN);
                    } else {
                        created.complete(status);
                    }
                });
            }
        } catch (Throwable ex) {
            created.complete(CancelStatus.UNKNOWN);
        }
        return created.minimalCompletionStage();
    }
}
