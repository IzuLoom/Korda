package io.github.izuloom.korda.device;

import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * Asynchronous handle observing a single typed DEV-C01 invocation.
 *
 * <p>Cancelling a derived future from {@link #result()} or cancelling a {@link #progress()}
 * subscription detaches only that observer and never cancels remote business work.
 *
 * @param <O> decoded terminal output type
 */
public interface CallHandle<O> {
    /**
     * Returns the single stable terminal outcome stage for this call.
     *
     * <p>Operational failures complete this stage exceptionally with {@link DeviceException} and
     * never resolve to {@code null}.
     *
     * @return non-null completion stage for the decoded output
     */
    CompletionStage<O> result();

    /**
     * Returns the single-subscriber coalescing progress publisher for this call.
     *
     * <p>Subscribers receive {@code onSubscribe} first, nonpositive demand fails with
     * {@link IllegalArgumentException}, intermediate updates coalesce to the latest sequence, and
     * the stream completes when {@link #result()} settles even without demand. For non-progress
     * methods the publisher completes empty.
     *
     * @return non-null progress publisher
     */
    Flow.Publisher<Progress> progress();

    /**
     * Submits an explicit cancellation request with a safe reason identifier.
     *
     * <p>The first authorized cancellation creates one attempt; repeated calls share that stage and
     * never resend. Non-cancellable methods fail with {@link DeviceException} carrying
     * {@code UNSUPPORTED}.
     *
     * @param reason safe reason identifier matching {@code [A-Za-z0-9_-]{1,128}}
     * @return completion stage resolving to a correlated {@link CancelAck} or failing with
     *     {@link DeviceException}
     * @throws NullPointerException if {@code reason} is null
     * @throws IllegalArgumentException if {@code reason} violates DEV-C01 plain ID syntax
     */
    CompletionStage<CancelAck> cancel(String reason);
}
