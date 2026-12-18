package io.github.izuloom.korda.harness.adk.internal.runtime;

import com.google.adk.events.Event;
import com.google.genai.types.Part;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.reactivex.rxjava3.core.FlowableSubscriber;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.reactivestreams.Subscription;

/**
 * Single-subscription, demand-1 bounded {@link FlowableSubscriber} for ADK {@link Event} streams
 * (AD-6 / AD-J10 / AD-R04).
 *
 * <p>Requests exactly one upstream item after processing the previous item, enforces the 64-entry
 * and 1 MiB hot-callback cap (coalescing adjacent transient partial text deltas while never
 * dropping mandatory terminal, usage, or tool events), tracks verified root-agent completion
 * separately from child agent completion, and never writes durable journal events a second time.</p>
 */
public final class OrderedSubscriber implements FlowableSubscriber<Event> {
    /** Maximum queued entries in the hot callback buffer per run. */
    public static final int MAX_BUFFERED_ENTRIES = 64;

    /** Maximum queued UTF-8 bytes in the hot callback buffer per run (1 MiB). */
    public static final int MAX_BUFFERED_BYTES = 1_048_576;

    private final String rootAgentName;
    private final String traceId;
    private final CompletableFuture<ObservationOutcome> completion = new CompletableFuture<>();
    private final Deque<BufferedEntry> buffer = new ArrayDeque<>();
    private final List<String> finalTexts = new ArrayList<>();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private volatile Subscription subscription;
    private int bufferedBytes;
    private boolean sawRootEndOfAgent;
    private boolean sawNonPartialTerminal;
    private String lastInvocationId;
    private String pendingConfirmationId;

    /**
     * Terminal outcome observed from one ADK {@link com.google.adk.runner.Runner} stream.
     *
     * @param finalText optional aggregated final visible assistant text
     * @param sawRootEndOfAgent whether the root agent explicitly signalled {@code endOfAgent=true}
     * @param sawNonPartialTerminal whether at least one non-partial final response arrived
     * @param lastInvocationId last observed ADK invocation identifier
     * @param pendingConfirmationId optional ADK confirmation request ID if awaiting approval
     */
    public record ObservationOutcome(
            Optional<String> finalText,
            boolean sawRootEndOfAgent,
            boolean sawNonPartialTerminal,
            Optional<String> lastInvocationId,
            Optional<String> pendingConfirmationId) {}

    /** Constructs a bounded ordered subscriber for one run rooted at {@code rootAgentName}. */
    public OrderedSubscriber(String rootAgentName, String traceId) {
        this.rootAgentName = AdkChecks.requireNonBlank(rootAgentName, "rootAgentName");
        this.traceId = AdkChecks.requireNonBlank(traceId, "traceId");
    }

    /** Returns the completion stage resolving once the stream completes, errors, or overflows. */
    public CompletableFuture<ObservationOutcome> completion() {
        return completion;
    }

    /** Cancels the upstream ADK subscription idempotently. */
    public void cancelUpstream() {
        if (cancelled.compareAndSet(false, true)) {
            Subscription s = subscription;
            if (s != null) {
                s.cancel();
            }
        }
    }

    /**
     * Enqueues a synthetic entry under the 64-entry / 1 MiB cap (used by AD-J10 backpressure
     * overflow tests to prove mandatory terminal records are never silently dropped).
     */
    public synchronized void offerBounded(boolean transientPartial, byte[] payload) {
        if (transientPartial && !buffer.isEmpty() && buffer.peekLast().transientPartial) {
            BufferedEntry prev = buffer.removeLast();
            bufferedBytes -= prev.sizeBytes;
            int mergedSize = prev.sizeBytes + payload.length;
            if (bufferedBytes + mergedSize > MAX_BUFFERED_BYTES) {
                cancelUpstream();
                throw AdkChecks.failure("CAPACITY", "Hot callback 1 MiB buffer exceeded", false, traceId);
            }
            buffer.addLast(new BufferedEntry(true, mergedSize));
            bufferedBytes += mergedSize;
            return;
        }
        if (buffer.size() >= MAX_BUFFERED_ENTRIES || bufferedBytes + payload.length > MAX_BUFFERED_BYTES) {
            cancelUpstream();
            throw AdkChecks.failure("CAPACITY", "Hot callback 64-entry or 1 MiB buffer exceeded", false, traceId);
        }
        buffer.addLast(new BufferedEntry(transientPartial, payload.length));
        bufferedBytes += payload.length;
    }

    /** Returns the current buffered entry count. */
    public synchronized int bufferedCount() {
        return buffer.size();
    }

    /** {@inheritDoc} */
    @Override
    public void onSubscribe(Subscription s) {
        this.subscription = s;
        if (cancelled.get()) {
            s.cancel();
            return;
        }
        s.request(1L);
    }

    /** {@inheritDoc} */
    @Override
    public void onNext(Event event) {
        if (cancelled.get() || completion.isDone()) {
            return;
        }
        try {
            if (event.invocationId() != null && !event.invocationId().isBlank()) {
                lastInvocationId = event.invocationId();
            }
            boolean partial = Boolean.TRUE.equals(event.partial().orElse(false));
            String visible = extractVisibleText(event);
            byte[] bytes = visible.getBytes(StandardCharsets.UTF_8);
            offerBounded(partial, bytes);
            if (!partial) {
                if (event.actions() != null) {
                    if (event.actions().endOfAgent() && rootAgentName.equals(event.author())) {
                        sawRootEndOfAgent = true;
                    }
                    if (!event.actions().requestedToolConfirmations().isEmpty()) {
                        pendingConfirmationId = event.actions().requestedToolConfirmations().keySet().iterator().next();
                    }
                }
                if (event.finalResponse() && !visible.isEmpty()) {
                    finalTexts.add(visible);
                    sawNonPartialTerminal = true;
                }
                // Drain buffer entry immediately once observed (serialized demand-1).
                synchronized (this) {
                    if (!buffer.isEmpty()) {
                        BufferedEntry removed = buffer.removeFirst();
                        bufferedBytes -= removed.sizeBytes;
                    }
                }
            }
            Subscription s = subscription;
            if (s != null && !cancelled.get()) {
                s.request(1L);
            }
        } catch (Throwable t) {
            cancelUpstream();
            completion.completeExceptionally(t);
        }
    }

    /** {@inheritDoc} */
    @Override
    public void onError(Throwable t) {
        completion.completeExceptionally(t);
    }

    /** {@inheritDoc} */
    @Override
    public void onComplete() {
        Optional<String> text = finalTexts.isEmpty()
                ? Optional.empty()
                : Optional.of(String.join("", finalTexts));
        completion.complete(new ObservationOutcome(
                text,
                sawRootEndOfAgent,
                sawNonPartialTerminal,
                Optional.ofNullable(lastInvocationId),
                Optional.ofNullable(pendingConfirmationId)));
    }

    /** Extracts only non-thought visible text parts from {@code event}. */
    private static String extractVisibleText(Event event) {
        if (event == null || event.content().isEmpty() || event.content().get().parts().isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Part p : event.content().get().parts().get()) {
            if (Boolean.TRUE.equals(p.thought().orElse(false))) {
                continue;
            }
            p.text().ifPresent(sb::append);
        }
        return sb.toString();
    }

    /** Internal hot-callback accounting entry. */
    private record BufferedEntry(boolean transientPartial, int sizeBytes) {}
}
